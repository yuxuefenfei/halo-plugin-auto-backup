import { flushPromises, mount } from "@vue/test-utils";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h } from "vue";
import type { ListResult, UploadLogItem } from "@/api/autobackup";

const { listUploadLogsMock, retryUploadLogMock, triggerBackupMock, toastMock } = vi.hoisted(() => ({
  listUploadLogsMock: vi.fn(),
  retryUploadLogMock: vi.fn(),
  triggerBackupMock: vi.fn(),
  toastMock: {
    success: vi.fn(),
    error: vi.fn(),
    warning: vi.fn(),
    info: vi.fn(),
  },
}));

vi.mock("@halo-dev/components", () => {
  const passThrough = (name: string) =>
    defineComponent({
      name,
      setup(_, { slots, attrs }) {
        return () =>
          h("div", attrs, [
            slots.header?.(),
            slots.default?.(),
            slots.description?.(),
            slots.popper?.(),
            slots.footer?.(),
          ]);
      },
    });
  const btn = defineComponent({
    name: "VButton",
    props: { disabled: Boolean, loading: Boolean },
    emits: ["click"],
    setup(props, { slots, emit, attrs }) {
      return () =>
        h(
          "button",
          {
            ...attrs,
            disabled: props.disabled || props.loading,
            onClick: () => emit("click"),
          },
          slots.default?.()
        );
    },
  });
  const dropdownItem = defineComponent({
    name: "VDropdownItem",
    props: { disabled: Boolean, selected: Boolean },
    emits: ["click"],
    setup(props, { slots, emit }) {
      return () =>
        h(
          "button",
          {
            type: "button",
            disabled: props.disabled,
            onClick: () => emit("click"),
          },
          slots.default?.()
        );
    },
  });
  return {
    IconArrowDown: passThrough("IconArrowDown"),
    IconMore: passThrough("IconMore"),
    IconRefreshLine: passThrough("IconRefreshLine"),
    IconUpload: passThrough("IconUpload"),
    Toast: toastMock,
    VAlert: passThrough("VAlert"),
    VButton: btn,
    VCard: passThrough("VCard"),
    VDropdown: passThrough("VDropdown"),
    VDropdownItem: dropdownItem,
    VEmpty: passThrough("VEmpty"),
    VLoading: passThrough("VLoading"),
    VModal: passThrough("VModal"),
    VPagination: passThrough("VPagination"),
    VSpace: passThrough("VSpace"),
    VTag: passThrough("VTag"),
  };
});

vi.mock("@/api/autobackup", () => ({
  UPLOAD_EVENTS_URL: "/apis/autobackup.wangwenzhu.cn/v1alpha1/upload-logs/events",
  listUploadLogs: listUploadLogsMock,
  retryUploadLog: retryUploadLogMock,
  triggerBackupAndUpload: triggerBackupMock,
  extractErrorMessage: (err: unknown, fallback = "error") =>
    err instanceof Error ? err.message : fallback,
}));

import AutoBackupView from "@/views/AutoBackupView.vue";

class MockEventSource {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSED = 2;
  static instances: MockEventSource[] = [];

  readyState = MockEventSource.CONNECTING;
  onopen: ((ev: Event) => void) | null = null;
  onerror: ((ev: Event) => void) | null = null;
  closed = false;
  private listeners = new Map<string, Array<(ev: MessageEvent) => void>>();

  constructor(public url: string) {
    MockEventSource.instances.push(this);
  }

  addEventListener(type: string, listener: (ev: MessageEvent) => void) {
    const arr = this.listeners.get(type) ?? [];
    arr.push(listener);
    this.listeners.set(type, arr);
  }

  close() {
    this.closed = true;
    this.readyState = MockEventSource.CLOSED;
  }

  emitOpen() {
    this.readyState = MockEventSource.OPEN;
    this.onopen?.(new Event("open"));
  }

  emitError(readyState: number) {
    this.readyState = readyState;
    this.onerror?.(new Event("error"));
  }

  emitUploadEvent(payload: unknown) {
    const handlers = this.listeners.get("upload-event") ?? [];
    const ev = { data: JSON.stringify(payload) } as MessageEvent;
    for (const h of handlers) {
      h(ev);
    }
  }
}

function makeUploadingLog(name = "log-1"): UploadLogItem {
  return {
    name,
    batchId: "batch-1",
    backupName: "backup-1",
    backupFilename: "halo-backup-1.zip",
    fileSize: 1024,
    channel: "BAIDU_NETDISK",
    channelDisplayName: "百度网盘",
    status: "UPLOADING",
    retryCount: 0,
    cleanedRemoteCount: 0,
    localFileExists: false,
  };
}

function pageResult(items: UploadLogItem[]): ListResult<UploadLogItem> {
  return { page: 1, size: 20, total: items.length, items };
}

describe("AutoBackupView SSE and polling lifecycle", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    MockEventSource.instances = [];
    vi.stubGlobal("EventSource", MockEventSource);
    listUploadLogsMock.mockReset();
    retryUploadLogMock.mockReset();
    triggerBackupMock.mockReset();
    toastMock.error.mockReset();
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("does not start polling after unmount when in-flight fetchLogs resolves", async () => {
    let resolveFetch!: (val: ListResult<UploadLogItem>) => void;
    listUploadLogsMock.mockReturnValueOnce(
      new Promise<ListResult<UploadLogItem>>((resolve) => {
        resolveFetch = resolve;
      })
    );

    const wrapper = mount(AutoBackupView);
    expect(listUploadLogsMock).toHaveBeenCalledTimes(1);

    wrapper.unmount();
    resolveFetch(pageResult([makeUploadingLog()]));
    await flushPromises();

    await vi.advanceTimersByTimeAsync(10000);
    expect(listUploadLogsMock).toHaveBeenCalledTimes(1);
  });

  it("degrades immediately to polling on fatal EventSource.CLOSED error", async () => {
    listUploadLogsMock.mockResolvedValue(pageResult([makeUploadingLog()]));
    const wrapper = mount(AutoBackupView);
    await flushPromises();

    const es = MockEventSource.instances[0];
    es.emitOpen();
    expect(listUploadLogsMock).toHaveBeenCalledTimes(1);

    es.emitError(MockEventSource.CLOSED);
    expect(es.closed).toBe(true);

    await vi.advanceTimersByTimeAsync(3100);
    await flushPromises();
    expect(listUploadLogsMock).toHaveBeenCalledTimes(2);
    wrapper.unmount();
  });

  it("resyncs logs on SSE reconnect after error", async () => {
    listUploadLogsMock.mockResolvedValue(pageResult([makeUploadingLog()]));
    const wrapper = mount(AutoBackupView);
    await flushPromises();

    const es = MockEventSource.instances[0];
    es.emitOpen();
    expect(listUploadLogsMock).toHaveBeenCalledTimes(1);

    es.emitError(MockEventSource.CONNECTING);
    es.emitOpen();
    await flushPromises();
    expect(listUploadLogsMock).toHaveBeenCalledTimes(2);
    wrapper.unmount();
  });

  it("ignores PROGRESS events for unlisted logs when filtering by FAILED on page 1", async () => {
    listUploadLogsMock.mockResolvedValue(pageResult([]));
    const wrapper = mount(AutoBackupView);
    await flushPromises();

    const es = MockEventSource.instances[0];
    es.emitOpen();

    const failedOption = wrapper.findAll("button").find((b) => b.text().trim() === "失败");
    expect(failedOption).toBeTruthy();
    await failedOption!.trigger("click");
    await flushPromises();
    expect(listUploadLogsMock).toHaveBeenCalledTimes(2);

    es.emitUploadEvent({
      type: "PROGRESS",
      logName: "other-uploading-log",
      status: "UPLOADING",
      progress: {
        stage: "UPLOADING_SLICES",
        completedParts: 1,
        totalParts: 5,
        uploadedBytes: 1024,
        totalBytes: 5120,
        percent: 20,
        message: "已传 1/5 片",
      },
    });
    await flushPromises();
    expect(listUploadLogsMock).toHaveBeenCalledTimes(2);
    wrapper.unmount();
  });
});
