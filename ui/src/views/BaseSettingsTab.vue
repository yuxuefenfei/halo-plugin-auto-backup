<script setup lang="ts">
import {
  IconArrowDown,
  Toast,
  VAlert,
  VButton,
  VDropdown,
  VDropdownItem,
  VLoading,
} from "@halo-dev/components";
import { computed, onMounted, reactive, ref } from "vue";
import {
  type BaseAutoBackupConfig,
  extractErrorMessage,
  getBaseConfig,
  updateBaseConfig,
} from "@/api/autobackup";

const loading = ref(true);
const loadError = ref<string | null>(null);
const saving = ref(false);

const timeUnitOptions: Array<{ label: string; value: "HOUR" | "DAY" }> = [
  { label: "小时", value: "HOUR" },
  { label: "天", value: "DAY" },
];

const intervalOptions = Array.from({ length: 30 }, (_, idx) => idx + 1);
const maxBackupOptions = [1, 2, 3, 4, 5, 10, 15, 20, 30];

const form = reactive<BaseAutoBackupConfig>({
  timeUnit: "DAY",
  interval: 3,
  maxBackupCount: 5,
  maxUploadLogCount: 200,
});

const timeUnitLabel = computed(
  () => timeUnitOptions.find((o) => o.value === form.timeUnit)?.label || "天"
);

async function loadData() {
  loading.value = true;
  loadError.value = null;
  try {
    const cfg = await getBaseConfig();
    form.timeUnit = cfg.timeUnit === "HOUR" ? "HOUR" : "DAY";
    form.interval = cfg.interval || 3;
    form.maxBackupCount = cfg.maxBackupCount || 5;
    form.maxUploadLogCount = cfg.maxUploadLogCount || 200;
  } catch (err) {
    const msg = extractErrorMessage(err, "加载基本设置失败");
    loadError.value = msg;
    Toast.error(msg);
  } finally {
    loading.value = false;
  }
}

async function handleSave() {
  const logCount = Number(form.maxUploadLogCount);
  if (!Number.isInteger(logCount) || logCount < 10 || logCount > 5000) {
    Toast.warning("上传日志最大保留条数需为 10 到 5000 之间的整数");
    return;
  }
  saving.value = true;
  try {
    const updated = await updateBaseConfig({
      timeUnit: form.timeUnit,
      interval: Number(form.interval) || 3,
      maxBackupCount: Number(form.maxBackupCount) || 5,
      maxUploadLogCount: logCount,
    });
    form.timeUnit = updated.timeUnit;
    form.interval = updated.interval;
    form.maxBackupCount = updated.maxBackupCount;
    form.maxUploadLogCount = updated.maxUploadLogCount;
    Toast.success("基本设置已保存并重新调度定时任务");
  } catch (err) {
    Toast.error(extractErrorMessage(err, "保存基本设置失败"));
  } finally {
    saving.value = false;
  }
}

onMounted(() => {
  loadData();
});
</script>

<template>
  <div class="base-settings-tab">
    <VLoading v-if="loading" />

    <div v-else-if="loadError" class="settings-container">
      <VAlert type="error" title="加载配置失败" :closable="false">
        <template #description>{{ loadError }}</template>
      </VAlert>
      <div class="form-actions">
        <VButton type="secondary" @click="loadData">重新加载</VButton>
      </div>
    </div>

    <div v-else class="settings-container">
      <div class="section-header">
        <h3 class="section-title">基本设置</h3>
        <p class="section-desc">配置自动备份周期、本地最大保留数量与云端上传日志保留上限。</p>
      </div>

      <div class="form-stack">
        <div class="form-item">
          <label class="field-label">自动备份周期</label>
          <div class="cycle-row">
            <span class="cycle-text">每</span>
            <VDropdown class="cycle-interval-dropdown">
              <button type="button" class="field-select-trigger">
                <span>{{ form.interval }}</span>
                <IconArrowDown class="caret-icon" />
              </button>
              <template #popper>
                <div class="dropdown-scroll">
                  <VDropdownItem
                    v-for="n in intervalOptions"
                    :key="n"
                    :selected="form.interval === n"
                    @click="form.interval = n"
                  >
                    {{ n }}
                  </VDropdownItem>
                </div>
              </template>
            </VDropdown>
            <VDropdown class="cycle-unit-dropdown">
              <button type="button" class="field-select-trigger">
                <span>{{ timeUnitLabel }}</span>
                <IconArrowDown class="caret-icon" />
              </button>
              <template #popper>
                <VDropdownItem
                  v-for="opt in timeUnitOptions"
                  :key="opt.value"
                  :selected="form.timeUnit === opt.value"
                  @click="form.timeUnit = opt.value"
                >
                  {{ opt.label }}
                </VDropdownItem>
              </template>
            </VDropdown>
            <span class="cycle-text">执行一次自动备份</span>
          </div>
          <span class="field-hint">保存后将立即按新周期重新调度定时备份任务</span>
        </div>

        <div class="form-item">
          <label class="field-label">备份最大保存数量</label>
          <VDropdown class="select-dropdown">
            <button type="button" class="field-select-trigger">
              <span>{{ form.maxBackupCount }} 份</span>
              <IconArrowDown class="caret-icon" />
            </button>
            <template #popper>
              <VDropdownItem
                v-for="n in maxBackupOptions"
                :key="n"
                :selected="form.maxBackupCount === n"
                @click="form.maxBackupCount = n"
              >
                {{ n }} 份
              </VDropdownItem>
            </template>
          </VDropdown>
          <span class="field-hint">本地清理会自动跳过尚在上传中的归档文件</span>
        </div>

        <div class="form-item">
          <label class="field-label">上传日志最大保留条数</label>
          <input
            v-model.number="form.maxUploadLogCount"
            type="number"
            min="10"
            max="5000"
            class="field-input"
          />
          <span class="field-hint">超出该数量后将按时间自动清理最旧的云端上传记录</span>
        </div>
      </div>

      <div class="form-actions">
        <VButton type="secondary" :loading="saving" @click="handleSave">保存</VButton>
      </div>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.base-settings-tab {
  padding: 20px 24px;
}

.settings-container {
  max-width: 560px;
}

.section-header {
  padding-bottom: 16px;
  margin-bottom: 20px;
  border-bottom: 1px solid #f3f4f6;
}

.section-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: #111827;
  line-height: 1.4;
}

.section-desc {
  margin: 4px 0 0;
  font-size: 13px;
  color: #6b7280;
  line-height: 1.5;
}

.form-stack {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.form-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.field-label {
  font-size: 13px;
  font-weight: 500;
  color: #374151;
}

.cycle-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.cycle-text {
  font-size: 13px;
  color: #4b5563;
}

.cycle-interval-dropdown {
  width: 96px;
}

.cycle-unit-dropdown {
  width: 108px;
}

.select-dropdown {
  width: 100%;
}

.dropdown-scroll {
  max-height: 240px;
  overflow-y: auto;
}

.field-input,
.field-select-trigger {
  width: 100%;
  height: 36px;
  padding: 0 12px;
  border: 1px solid #d1d5db;
  border-radius: 6px;
  font-size: 13px;
  color: #111827;
  background: #ffffff;
  box-sizing: border-box;
  transition: border-color 0.15s ease, box-shadow 0.15s ease, background-color 0.15s ease;
}

.field-input {
  &:hover {
    border-color: #9ca3af;
  }

  &:focus {
    outline: none;
    border-color: #111827;
    box-shadow: 0 0 0 2px rgba(17, 24, 39, 0.08);
  }
}

.field-select-trigger {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  cursor: pointer;

  &:hover {
    border-color: #9ca3af;
    background: #f9fafb;
  }

  &:focus-visible {
    outline: none;
    border-color: #111827;
    box-shadow: 0 0 0 2px rgba(17, 24, 39, 0.08);
  }
}

.caret-icon {
  width: 16px;
  height: 16px;
  color: #6b7280;
  flex-shrink: 0;
}

.field-hint {
  font-size: 12px;
  color: #6b7280;
  line-height: 1.5;
}

.form-actions {
  margin-top: 24px;
  padding-top: 16px;
  border-top: 1px solid #f3f4f6;
  display: flex;
  justify-content: flex-start;
}
</style>
