<script setup lang="ts">
import {
  IconArrowDown,
  IconClipboardLine,
  IconExternalLinkLine,
  IconLink,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDropdown,
  VDropdownItem,
  VLoading,
  VSpace,
  VSwitch,
  VTag,
} from "@halo-dev/components";
import { computed, onMounted, reactive, ref } from "vue";
import {
  type BaiduAuthStatus,
  type ConnectionTestResult,
  type MaskedBaiduConfig,
  type RetentionMode,
  exchangeBaiduAuthCode,
  extractErrorMessage,
  getBaiduAuthStatus,
  getBaiduAuthUrl,
  getBaiduConfig,
  testBaiduConnection,
  updateBaiduConfig,
} from "@/api/autobackup";

const loading = ref(true);
const saving = ref(false);
const generatingUrl = ref(false);
const bindingCode = ref(false);
const testingConnection = ref(false);

const maskedInfo = ref<MaskedBaiduConfig | null>(null);
const authStatus = ref<BaiduAuthStatus | null>(null);
const authorizeUrl = ref("");
const authCode = ref("");
const testResult = ref<ConnectionTestResult | null>(null);

const retentionOptions: Array<{ label: string; value: RetentionMode }> = [
  { label: "关闭（不自动清理远端旧备份）", value: "NONE" },
  { label: "按最大保留份数", value: "COUNT" },
  { label: "按保留天数", value: "DAYS" },
];

const form = reactive({
  enabled: false,
  appKey: "",
  secretKey: "",
  appName: "",
  remoteDir: "halo-backups",
  retentionMode: "NONE" as RetentionMode,
  retentionCount: 5,
  retentionDays: 30,
  fallbackRefreshToken: "",
});

const selectedRetentionLabel = computed(
  () =>
    retentionOptions.find((o) => o.value === form.retentionMode)?.label ||
    "关闭（不自动清理远端旧备份）"
);

function formatDateTime(iso?: string | null): string {
  if (!iso) {
    return "-";
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return iso;
  }
  return date.toLocaleString();
}

async function loadData() {
  loading.value = true;
  try {
    const [cfg, status] = await Promise.all([getBaiduConfig(), getBaiduAuthStatus()]);
    maskedInfo.value = cfg;
    authStatus.value = status;
    form.enabled = cfg.enabled;
    form.appKey = cfg.appKey || "";
    form.secretKey = "";
    form.appName = cfg.appName || "";
    form.remoteDir = cfg.remoteDir ?? "halo-backups";
    form.retentionMode = (cfg.retentionMode || "NONE") as RetentionMode;
    form.retentionCount = cfg.retentionCount || 5;
    form.retentionDays = cfg.retentionDays || 30;
    form.fallbackRefreshToken = "";
  } catch (err) {
    Toast.error(extractErrorMessage(err, "加载百度网盘配置失败"));
  } finally {
    loading.value = false;
  }
}

async function handleSaveConfig() {
  saving.value = true;
  try {
    const updated = await updateBaiduConfig({
      enabled: form.enabled,
      appKey: form.appKey.trim(),
      secretKey: form.secretKey.trim() || undefined,
      appName: form.appName.trim(),
      remoteDir: form.remoteDir.trim(),
      retentionMode: form.retentionMode,
      retentionCount: Number(form.retentionCount) || 5,
      retentionDays: Number(form.retentionDays) || 30,
      fallbackRefreshToken: form.fallbackRefreshToken.trim() || undefined,
    });
    maskedInfo.value = updated;
    form.secretKey = "";
    form.fallbackRefreshToken = "";
    authStatus.value = await getBaiduAuthStatus();
    Toast.success("百度网盘配置已保存");
  } catch (err) {
    Toast.error(extractErrorMessage(err, "保存百度网盘配置失败"));
  } finally {
    saving.value = false;
  }
}

async function handleGenerateAuthUrl() {
  generatingUrl.value = true;
  try {
    authorizeUrl.value = await getBaiduAuthUrl(form.appKey.trim() || undefined);
    Toast.success("授权链接已生成，请打开并复制授权码");
  } catch (err) {
    Toast.error(extractErrorMessage(err, "生成授权链接失败"));
  } finally {
    generatingUrl.value = false;
  }
}

function handleOpenAuthUrl() {
  if (!authorizeUrl.value) {
    return;
  }
  window.open(authorizeUrl.value, "_blank", "noopener,noreferrer");
}

async function handleCopyAuthUrl() {
  if (!authorizeUrl.value) {
    return;
  }
  try {
    await navigator.clipboard.writeText(authorizeUrl.value);
    Toast.success("授权链接已复制到剪贴板");
  } catch {
    Toast.info("请手动复制下方授权链接");
  }
}

async function handleBindAuthCode() {
  if (!authCode.value.trim()) {
    Toast.warning("请先输入百度网盘返回的授权码");
    return;
  }
  bindingCode.value = true;
  try {
    authStatus.value = await exchangeBaiduAuthCode(authCode.value.trim());
    authCode.value = "";
    Toast.success("百度网盘 OAuth 授权绑定成功");
  } catch (err) {
    Toast.error(extractErrorMessage(err, "授权码换取 Token 失败"));
  } finally {
    bindingCode.value = false;
  }
}

async function handleTestConnection() {
  testingConnection.value = true;
  testResult.value = null;
  try {
    const result = await testBaiduConnection();
    testResult.value = result;
    if (result.success) {
      Toast.success("百度网盘连通性测试通过");
    } else {
      Toast.error(result.message || "连通性测试失败");
    }
  } catch (err) {
    const msg = extractErrorMessage(err, "测试连接请求失败");
    testResult.value = {
      success: false,
      message: msg,
      remoteDirectory: "",
      accountInfo: "",
    };
    Toast.error(msg);
  } finally {
    testingConnection.value = false;
  }
}

onMounted(() => {
  loadData();
});
</script>

<template>
  <div class="baidu-tab">
    <VLoading v-if="loading" />

    <div v-else class="baidu-grid">
      <!-- 常规配置卡片 -->
      <VCard>
        <template #header>
          <div class="panel-header">
            <div>
              <h3 class="panel-title">百度网盘存储配置</h3>
              <p class="panel-desc">
                使用百度网盘开放平台 REST API 直连，支持 4MB 流式分片上传与远端安全清理。
              </p>
            </div>
            <div class="switch-row">
              <span class="switch-label">启用自动上传</span>
              <VSwitch v-model="form.enabled" />
            </div>
          </div>
        </template>

        <div class="form-grid">
          <div class="form-item">
            <label class="field-label">AppKey</label>
            <input
              v-model="form.appKey"
              type="text"
              class="field-input"
              placeholder="请输入百度网盘开放平台应用 AppKey"
            />
          </div>

          <div class="form-item">
            <label class="field-label">
              SecretKey
              <span v-if="maskedInfo?.hasSecretKey" class="secret-badge">
                已配置（{{ maskedInfo.maskedSecretKey }}）
              </span>
            </label>
            <input
              v-model="form.secretKey"
              type="password"
              autocomplete="new-password"
              class="field-input"
              :placeholder="
                maskedInfo?.hasSecretKey
                  ? '留空则保持当前 SecretKey 不变'
                  : '请输入百度网盘开放平台应用 SecretKey'
              "
            />
          </div>

          <div class="form-item">
            <label class="field-label">开放平台应用名称（appName）</label>
            <input
              v-model="form.appName"
              type="text"
              class="field-input"
              placeholder="例如：halo-auto-backup（决定 /apps/<应用名> 根路径）"
            />
          </div>

          <div class="form-item">
            <label class="field-label">远端保存子目录</label>
            <input
              v-model="form.remoteDir"
              type="text"
              class="field-input"
              placeholder="例如：halo-backups（可留空）"
            />
            <span class="field-hint">
              实际上传路径：/apps/{{ form.appName || "<应用名>"
              }}{{ form.remoteDir ? "/" + form.remoteDir.replace(/^\/+|\/+$/g, "") : "" }}/
            </span>
          </div>

          <div class="form-item">
            <label class="field-label">远端保留策略</label>
            <VDropdown class="select-dropdown">
              <button type="button" class="field-select-trigger">
                <span>{{ selectedRetentionLabel }}</span>
                <IconArrowDown class="caret-icon" />
              </button>
              <template #popper>
                <VDropdownItem
                  v-for="opt in retentionOptions"
                  :key="opt.value"
                  :selected="form.retentionMode === opt.value"
                  @click="form.retentionMode = opt.value"
                >
                  {{ opt.label }}
                </VDropdownItem>
              </template>
            </VDropdown>
          </div>

          <div v-if="form.retentionMode === 'COUNT'" class="form-item">
            <label class="field-label">远端最大保留份数</label>
            <input
              v-model.number="form.retentionCount"
              type="number"
              min="1"
              max="1000"
              class="field-input"
            />
          </div>

          <div v-if="form.retentionMode === 'DAYS'" class="form-item">
            <label class="field-label">远端保留天数</label>
            <input
              v-model.number="form.retentionDays"
              type="number"
              min="1"
              max="3650"
              class="field-input"
            />
          </div>

          <div class="form-item form-item-full">
            <label class="field-label">
              兜底 Refresh Token（可选）
              <span v-if="maskedInfo?.hasFallbackRefreshToken" class="secret-badge">
                已配置（{{ maskedInfo.maskedFallbackRefreshToken }}）
              </span>
            </label>
            <input
              v-model="form.fallbackRefreshToken"
              type="password"
              autocomplete="new-password"
              class="field-input"
              :placeholder="
                maskedInfo?.hasFallbackRefreshToken
                  ? '留空则保持现有兜底 refresh_token 不变'
                  : '仅在未走 OAuth 授权码流程或内部 Token 丢失时作为兜底使用'
              "
            />
          </div>
        </div>

        <template #footer>
          <div class="panel-actions">
            <VButton type="secondary" :loading="saving" @click="handleSaveConfig">
              保存配置
            </VButton>
          </div>
        </template>
      </VCard>

      <!-- OAuth 授权与连通性卡片 -->
      <VCard>
        <template #header>
          <div class="panel-header">
            <div>
              <h3 class="panel-title">OAuth 2.0 授权与连通性测试</h3>
              <p class="panel-desc">
                先保存 AppKey / SecretKey 与应用名，再通过 oob 模式获取授权码完成绑定。动态 Token
                将托管在 Halo 内部 Secret 中并自动续期。
              </p>
            </div>
            <VTag :theme="authStatus?.authorized ? 'primary' : 'default'">
              {{ authStatus?.authorized ? "已授权" : "未授权" }}
            </VTag>
          </div>
        </template>

        <div class="status-box">
          <div class="status-row">
            <span class="status-key">当前状态：</span>
            <span>
              {{ authStatus?.authorized ? "已完成 OAuth 授权" : "尚未绑定动态 Token" }}
              <template v-if="!authStatus?.authorized && authStatus?.hasFallbackRefreshToken">
                （已配置兜底 Refresh Token）
              </template>
            </span>
          </div>
          <div class="status-row">
            <span class="status-key">Access Token 摘要：</span>
            <code>{{ authStatus?.maskedAccessToken || "-" }}</code>
          </div>
          <div class="status-row">
            <span class="status-key">Token 到期时间：</span>
            <span>{{ formatDateTime(authStatus?.expiresAt) }}</span>
          </div>
          <div class="status-row">
            <span class="status-key">最近更新时间：</span>
            <span>{{ formatDateTime(authStatus?.updatedAt) }}</span>
          </div>
        </div>

        <div class="oauth-steps">
          <div class="step-block">
            <div class="step-title">第一步：生成授权链接（oob 模式）</div>
            <VSpace>
              <VButton
                type="default"
                :loading="generatingUrl"
                @click="handleGenerateAuthUrl"
              >
                <template #icon>
                  <IconLink class="btn-icon" />
                </template>
                生成授权链接
              </VButton>
              <VButton v-if="authorizeUrl" type="secondary" @click="handleOpenAuthUrl">
                <template #icon>
                  <IconExternalLinkLine class="btn-icon" />
                </template>
                打开授权页面
              </VButton>
              <VButton v-if="authorizeUrl" type="default" @click="handleCopyAuthUrl">
                <template #icon>
                  <IconClipboardLine class="btn-icon" />
                </template>
                复制链接
              </VButton>
            </VSpace>
            <input
              v-if="authorizeUrl"
              :value="authorizeUrl"
              readonly
              class="field-input readonly-url"
            />
          </div>

          <div class="step-block">
            <div class="step-title">第二步：回填授权码并完成绑定</div>
            <div class="code-row">
              <input
                v-model="authCode"
                type="text"
                class="field-input"
                placeholder="粘贴百度网盘授权页面返回的授权码（code）"
              />
              <VButton
                type="secondary"
                :loading="bindingCode"
                @click="handleBindAuthCode"
              >
                绑定授权码
              </VButton>
            </div>
          </div>

          <div class="step-block">
            <div class="step-title">第三步：验证连通性与远端目录权限</div>
            <VSpace>
              <VButton
                type="secondary"
                :loading="testingConnection"
                @click="handleTestConnection"
              >
                测试连接
              </VButton>
            </VSpace>
            <div v-if="testResult" class="test-result">
              <VAlert
                :type="testResult.success ? 'success' : 'error'"
                :title="testResult.success ? '连接测试成功' : '连接测试失败'"
                :closable="false"
              >
                <template #description>
                  <div>{{ testResult.message }}</div>
                  <div v-if="testResult.accountInfo">账号：{{ testResult.accountInfo }}</div>
                  <div v-if="testResult.remoteDirectory">
                    目标目录：<code>{{ testResult.remoteDirectory }}</code>
                  </div>
                </template>
              </VAlert>
            </div>
          </div>
        </div>
      </VCard>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.baidu-tab {
  padding: 16px;
}

.baidu-grid {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.panel-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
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

.switch-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.switch-label {
  font-size: 13px;
  color: #374151;
}

.form-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 14px;
}

.form-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.form-item-full {
  grid-column: 1 / -1;
}

.field-label {
  font-size: 13px;
  font-weight: 500;
  color: #374151;
}

.secret-badge {
  margin-left: 6px;
  font-size: 12px;
  font-weight: 400;
  color: #059669;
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

.status-box {
  background: #f9fafb;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
  padding: 12px 14px;
  margin-bottom: 16px;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 8px;
  font-size: 13px;
  color: #374151;
}

.status-key {
  color: #6b7280;
}

.oauth-steps {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.step-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.step-title {
  font-size: 13px;
  font-weight: 600;
  color: #1f2937;
}

.readonly-url {
  background: #f3f4f6;
  color: #374151;
}

.btn-icon {
  width: 15px;
  height: 15px;
}

.code-row {
  display: flex;
  gap: 10px;
  align-items: center;
}

.test-result {
  margin-top: 6px;
}
</style>
