<script setup lang="ts">
import {
  IconArrowDown,
  Toast,
  VButton,
  VCard,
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
  try {
    const cfg = await getBaseConfig();
    form.timeUnit = cfg.timeUnit === "HOUR" ? "HOUR" : "DAY";
    form.interval = cfg.interval || 3;
    form.maxBackupCount = cfg.maxBackupCount || 5;
    form.maxUploadLogCount = cfg.maxUploadLogCount || 200;
  } catch (err) {
    Toast.error(extractErrorMessage(err, "加载基本设置失败"));
  } finally {
    loading.value = false;
  }
}

async function handleSave() {
  saving.value = true;
  try {
    const updated = await updateBaseConfig({
      timeUnit: form.timeUnit,
      interval: Number(form.interval) || 3,
      maxBackupCount: Number(form.maxBackupCount) || 5,
      maxUploadLogCount: Number(form.maxUploadLogCount) || 200,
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

    <VCard v-else>
      <template #header>
        <div class="panel-header">
          <div>
            <h3 class="panel-title">基本设置</h3>
            <p class="panel-desc">配置自动备份周期、本地最大保留数量与云端上传日志保留上限。</p>
          </div>
        </div>
      </template>

      <div class="form-grid">
        <div class="form-item">
          <label class="field-label">按天/小时</label>
          <VDropdown class="select-dropdown">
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
        </div>

        <div class="form-item">
          <label class="field-label">时间间隔</label>
          <VDropdown class="select-dropdown">
            <button type="button" class="field-select-trigger">
              <span>{{ form.interval }} {{ timeUnitLabel }}</span>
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
                {{ n }}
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

      <template #footer>
        <div class="panel-actions">
          <VButton type="secondary" :loading="saving" @click="handleSave">保存</VButton>
        </div>
      </template>
    </VCard>
  </div>
</template>

<style lang="scss" scoped>
.base-settings-tab {
  padding: 16px;
}

.panel-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  width: 100%;
}

.panel-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: #111827;
}

.panel-desc {
  margin: 4px 0 0;
  font-size: 13px;
  color: #6b7280;
}

.form-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 16px;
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

.field-input {
  width: 100%;
  padding: 8px 10px;
  border: 1px solid #d1d5db;
  border-radius: 6px;
  font-size: 13px;
  color: #111827;
  background: #ffffff;
  box-sizing: border-box;

  &:focus {
    outline: none;
    border-color: #111827;
  }
}

.select-dropdown {
  width: 100%;
}

.dropdown-scroll {
  max-height: 240px;
  overflow-y: auto;
}

.field-select-trigger {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  border: 1px solid #d1d5db;
  border-radius: 6px;
  font-size: 13px;
  color: #111827;
  background: #ffffff;
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease;

  &:hover {
    border-color: #9ca3af;
    background: #f9fafb;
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
}

.panel-actions {
  width: 100%;
  display: flex;
  justify-content: flex-end;
}
</style>
