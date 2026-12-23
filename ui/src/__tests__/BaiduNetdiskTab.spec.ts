import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h } from "vue";
import type { MaskedBaiduConfig } from "@/api/autobackup";

const { getBaiduConfigMock, getBaiduAuthStatusMock, updateBaiduConfigMock, toastMock } = vi.hoisted(
  () => ({
    getBaiduConfigMock: vi.fn(),
    getBaiduAuthStatusMock: vi.fn(),
    updateBaiduConfigMock: vi.fn(),
    toastMock: {
      success: vi.fn(),
      error: vi.fn(),
      warning: vi.fn(),
      info: vi.fn(),
    },
  })
);

vi.mock("@halo-dev/components", () => {
  const passThrough = (name: string) =>
    defineComponent({
      name,
      setup(_, { slots, attrs }) {
        return () =>
          h("div", attrs, [slots.default?.(), slots.description?.(), slots.popper?.()]);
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
  const vSwitch = defineComponent({
    name: "VSwitch",
    props: { modelValue: Boolean },
    emits: ["update:modelValue"],
    setup(props, { emit }) {
      return () =>
        h("input", {
          type: "checkbox",
          checked: props.modelValue,
          onChange: (e: Event) => emit("update:modelValue", (e.target as HTMLInputElement).checked),
        });
    },
  });
  return {
    IconArrowDown: passThrough("IconArrowDown"),
    IconClipboardLine: passThrough("IconClipboardLine"),
    IconExternalLinkLine: passThrough("IconExternalLinkLine"),
    Toast: toastMock,
    VAlert: defineComponent({
      name: "VAlert",
      props: { title: String },
      setup(props, { slots, attrs }) {
        return () =>
          h("div", attrs, [props.title, slots.default?.(), slots.description?.()]);
      },
    }),
    VButton: btn,
    VDropdown: passThrough("VDropdown"),
    VDropdownItem: passThrough("VDropdownItem"),
    VLoading: passThrough("VLoading"),
    VSpace: passThrough("VSpace"),
    VSwitch: vSwitch,
    VTag: passThrough("VTag"),
  };
});

vi.mock("@/api/autobackup", () => ({
  getBaiduConfig: getBaiduConfigMock,
  getBaiduAuthStatus: getBaiduAuthStatusMock,
  updateBaiduConfig: updateBaiduConfigMock,
  getBaiduAuthUrl: vi.fn(),
  exchangeBaiduAuthCode: vi.fn(),
  testBaiduConnection: vi.fn(),
  extractErrorMessage: (err: unknown, fallback = "error") =>
    err instanceof Error ? err.message : fallback,
}));

import BaiduNetdiskTab from "@/views/BaiduNetdiskTab.vue";

function makeConfig(overrides: Partial<MaskedBaiduConfig> = {}): MaskedBaiduConfig {
  return {
    enabled: false,
    appKey: "k1",
    hasSecretKey: true,
    maskedSecretKey: "s***1",
    appName: "demo",
    remoteDir: "halo-backups",
    retentionMode: "NONE",
    retentionCount: 5,
    retentionDays: 30,
    ...overrides,
  };
}

describe("BaiduNetdiskTab safety and validation", () => {
  beforeEach(() => {
    getBaiduConfigMock.mockReset();
    getBaiduAuthStatusMock.mockReset();
    updateBaiduConfigMock.mockReset();
    toastMock.warning.mockReset();
    toastMock.error.mockReset();
    getBaiduAuthStatusMock.mockResolvedValue({
      authorized: false,
      maskedAccessToken: "",
    });
  });

  it("renders load error panel instead of editable form when initial load fails", async () => {
    getBaiduConfigMock.mockRejectedValueOnce(new Error("network down"));

    const wrapper = mount(BaiduNetdiskTab);
    await flushPromises();

    expect(wrapper.text()).toContain("加载配置失败");
    expect(wrapper.text()).toContain("重新加载");
    expect(wrapper.text()).not.toContain("保存配置");
  });

  it("requires both appKey and hasSecretKey before enabling auth buttons", async () => {
    getBaiduConfigMock.mockResolvedValueOnce(makeConfig({ hasSecretKey: false }));
    const withoutSecret = mount(BaiduNetdiskTab);
    await flushPromises();
    const authBtn1 = withoutSecret
      .findAll("button")
      .find((b) => b.text().includes("前往百度授权"));
    expect(authBtn1?.attributes("disabled")).toBeDefined();

    getBaiduConfigMock.mockResolvedValueOnce(makeConfig({ hasSecretKey: true }));
    const withSecret = mount(BaiduNetdiskTab);
    await flushPromises();
    const authBtn2 = withSecret.findAll("button").find((b) => b.text().includes("前往百度授权"));
    expect(authBtn2?.attributes("disabled")).toBeUndefined();
  });

  it("blocks invalid retentionCount before calling updateBaiduConfig", async () => {
    getBaiduConfigMock.mockResolvedValueOnce(
      makeConfig({ retentionMode: "COUNT", retentionCount: 5 })
    );

    const wrapper = mount(BaiduNetdiskTab);
    await flushPromises();

    const numberInput = wrapper.find('input[type="number"]');
    await numberInput.setValue("1.5");

    const saveBtn = wrapper.findAll("button").find((b) => b.text().trim() === "保存配置");
    expect(saveBtn).toBeTruthy();
    await saveBtn!.trigger("click");
    await flushPromises();

    expect(toastMock.warning).toHaveBeenCalledTimes(1);
    expect(updateBaiduConfigMock).not.toHaveBeenCalled();
  });
});
