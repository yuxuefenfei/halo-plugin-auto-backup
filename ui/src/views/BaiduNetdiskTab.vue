<script setup lang="ts">
import {
  IconArrowDown,
  IconClipboardLine,
  IconExternalLinkLine,
  Toast,
  VAlert,
  VButton,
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
const loadError = ref<string | null>(null);
const saving = ref(false);
const openingAuthUrl = ref(false);
const copyingAuthUrl = ref(false);
const bindingCode = ref(false);
const testingConnection = ref(false);
const showReauthPanel = ref(false);

const maskedInfo = ref<MaskedBaiduConfig | null>(null);
const authStatus = ref<BaiduAuthStatus | null>(null);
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
});

const selectedRetentionLabel = computed(
  () =>
    retentionOptions.find((o) => o.value === form.retentionMode)?.label ||
    "关闭（不自动清理远端旧备份）"
);

const previewRemotePath = computed(() => {
  const app = form.appName.trim() || "<应用名>";
  const dir = form.remoteDir.trim().replace(/^\/+|\/+$/g, "");
  return dir ? `/apps/${app}/${dir}/` : `/apps/${app}/`;
});

const hasUnsavedChanges = computed(() => {
  const saved = maskedInfo.value;
  if (!saved) {
    return false;
  }
  return (
    form.enabled !== saved.enabled ||
    form.appKey.trim() !== (saved.appKey || "") ||
    form.secretKey.trim().length > 0 ||
    form.appName.trim() !== (saved.appName || "") ||
    form.remoteDir.trim() !== (saved.remoteDir ?? "halo-backups") ||
    form.retentionMode !== ((saved.retentionMode || "NONE") as RetentionMode) ||
    Number(form.retentionCount) !== (saved.retentionCount || 5) ||
    Number(form.retentionDays) !== (saved.retentionDays || 30)
  );
});

const hasSavedCredentials = computed(() =>
  Boolean(maskedInfo.value?.appKey?.trim() && maskedInfo.value?.hasSecretKey)
);

const canStartAuth = computed(() => !hasUnsavedChanges.value && hasSavedCredentials.value);

const canTestConnection = computed(
  () => !hasUnsavedChanges.value && Boolean(authStatus.value?.authorized)
);

const showAuthPanel = computed(() => !authStatus.value?.authorized || showReauthPanel.value);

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

/**
 * 兼容直接粘贴授权码、code=xxx 片段或整段回调链接，自动提取出纯净的 code 值。
 */
function extractAuthCode(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) {
    return "";
  }
  const match = trimmed.match(/(?:[?&#]|^)code=([^&#\s]+)/i);
  if (match?.[1]) {
    try {
      return decodeURIComponent(match[1]).trim();
    } catch {
      return match[1].trim();
    }
  }
  return trimmed;
}

function applyConfigToForm(cfg: MaskedBaiduConfig) {
  form.enabled = cfg.enabled;
  form.appKey = cfg.appKey || "";
  form.secretKey = "";
  form.appName = cfg.appName || "";
  form.remoteDir = cfg.remoteDir ?? "halo-backups";
  form.retentionMode = (cfg.retentionMode || "NONE") as RetentionMode;
  form.retentionCount = cfg.retentionCount || 5;
  form.retentionDays = cfg.retentionDays || 30;
}

async function loadData() {
  loading.value = true;
  loadError.value = null;
  try {
    const [cfg, status] = await Promise.all([getBaiduConfig(), getBaiduAuthStatus()]);
    maskedInfo.value = cfg;
    authStatus.value = status;
    applyConfigToForm(cfg);
  } catch (err) {
    const msg = extractErrorMessage(err, "加载百度网盘配置失败");
    loadError.value = msg;
    Toast.error(msg);
  } finally {
    loading.value = false;
  }
}

async function copyText(text: string): Promise<boolean> {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // 非安全上下文或权限受限时降级为 execCommand
    }
  }
  try {
    const textarea = document.createElement("textarea");
    textarea.value = text;
    textarea.setAttribute("readonly", "");
    textarea.style.position = "fixed";
    textarea.style.opacity = "0";
    document.body.appendChild(textarea);
    textarea.select();
    const ok = document.execCommand("copy");
    document.body.removeChild(textarea);
    return ok;
  } catch {
    return false;
  }
}

async function handleSaveConfig() {
  const hasSecret = Boolean(form.secretKey.trim() || maskedInfo.value?.hasSecretKey);
  if (form.enabled && (!form.appKey.trim() || !hasSecret || !form.appName.trim())) {
    Toast.warning("启用自动上传前，请先填写 AppKey、SecretKey 与应用名称");
    return;
  }

  const retentionCount = Number(form.retentionCount);
  if (
    form.retentionMode === "COUNT" &&
    (!Number.isInteger(retentionCount) || retentionCount < 1 || retentionCount > 1000)
  ) {
    Toast.warning("远端最大保留份数需为 1 到 1000 之间的整数");
    return;
  }

  const retentionDays = Number(form.retentionDays);
  if (
    form.retentionMode === "DAYS" &&
    (!Number.isInteger(retentionDays) || retentionDays < 1 || retentionDays > 3650)
  ) {
    Toast.warning("远端保留天数需为 1 到 3650 之间的整数");
    return;
  }

  const normalizedCount =
    Number.isInteger(retentionCount) && retentionCount >= 1 && retentionCount <= 1000
      ? retentionCount
      : 5;
  const normalizedDays =
    Number.isInteger(retentionDays) && retentionDays >= 1 && retentionDays <= 3650
      ? retentionDays
      : 30;

  const wasAuthorized = Boolean(authStatus.value?.authorized);
  saving.value = true;
  try {
    const updated = await updateBaiduConfig({
      enabled: form.enabled,
      appKey: form.appKey.trim(),
      secretKey: form.secretKey.trim() || undefined,
      appName: form.appName.trim(),
      remoteDir: form.remoteDir.trim(),
      retentionMode: form.retentionMode,
      retentionCount: normalizedCount,
      retentionDays: normalizedDays,
    });
    maskedInfo.value = updated;
    applyConfigToForm(updated);
    testResult.value = null;

    let refreshedStatus = authStatus.value;
    try {
      refreshedStatus = await getBaiduAuthStatus();
      authStatus.value = refreshedStatus;
    } catch {
      Toast.warning("配置已保存，但刷新授权状态失败，请稍后刷新页面");
      return;
    }

    if (wasAuthorized && !refreshedStatus?.authorized) {
      showReauthPanel.value = true;
      Toast.warning("AppKey 已变更，原授权已清除，请重新完成 OAuth 授权");
    } else {
      Toast.success("百度网盘配置已保存");
    }
  } catch (err) {
    Toast.error(extractErrorMessage(err, "保存百度网盘配置失败"));
  } finally {
    saving.value = false;
  }
}

async function handleOpenBaiduAuth() {
  openingAuthUrl.value = true;
  // 同步预开空白窗口以保留用户激活态，并立即断开 opener 防反向 tabnabbing；
  // 不传 noopener 特性，避免正常打开时 window.open 按规范恒返回 null。
  const popup = window.open("about:blank", "_blank");
  if (popup) {
    popup.opener = null;
  }
  try {
    const url = await getBaiduAuthUrl();
    const parsed = new URL(url);
    if (parsed.protocol !== "https:") {
      throw new Error("授权链接协议异常，仅允许打开 HTTPS 地址");
    }
    if (popup && !popup.closed) {
      popup.location.href = url;
    } else {
      const copied = await copyText(url);
      Toast.info(
        copied
          ? "浏览器拦截了新标签页，已自动复制授权链接，请手动粘贴打开"
          : "浏览器拦截了新标签页，请点击右侧「复制链接」后手动打开"
      );
    }
  } catch (err) {
    if (popup && !popup.closed) {
      popup.close();
    }
    Toast.error(extractErrorMessage(err, "获取授权链接失败"));
  } finally {
    openingAuthUrl.value = false;
  }
}

async function handleCopyAuthUrl() {
  copyingAuthUrl.value = true;
  try {
    const url = await getBaiduAuthUrl();
    const copied = await copyText(url);
    if (copied) {
      Toast.success("授权链接已复制到剪贴板");
    } else {
      Toast.warning("当前环境不支持自动复制，请点击「前往百度授权」打开");
    }
  } catch (err) {
    Toast.error(extractErrorMessage(err, "复制授权链接失败"));
  } finally {
    copyingAuthUrl.value = false;
  }
}

async function handleBindAuthCode() {
  if (!canStartAuth.value || bindingCode.value) {
    return;
  }
  const code = extractAuthCode(authCode.value);
  if (!code) {
    Toast.warning("请先输入百度网盘返回的授权码");
    return;
  }
  bindingCode.value = true;
  try {
    authStatus.value = await exchangeBaiduAuthCode(code);
    authCode.value = "";
    showReauthPanel.value = false;
    // 绑定完成后自动执行一次连通性测试，第一时间校验 appName 与远端目录权限
    await handleTestConnection(true);
  } catch (err) {
    Toast.error(extractErrorMessage(err, "授权码换取 Token 失败"));
  } finally {
    bindingCode.value = false;
  }
}

async function handleTestConnection(fromAutoBind = false) {
  testingConnection.value = true;
  testResult.value = null;
  try {
    const result = await testBaiduConnection();
    testResult.value = result;
    if (result.success) {
      Toast.success(fromAutoBind ? "授权绑定成功，且连通性测试通过" : "百度网盘连通性测试通过");
    } else {
      Toast.error(
        fromAutoBind
          ? `授权已绑定，但连通性测试失败：${result.message || "请核对应用名或目录权限"}`
          : result.message || "连通性测试失败"
      );
    }
  } catch (err) {
    const msg = extractErrorMessage(err, "测试连接请求失败");
    testResult.value = {
      success: false,
      message: msg,
      remoteDirectory: "",
      accountInfo: "",
    };
    Toast.error(fromAutoBind ? `授权已绑定，但连通性测试失败：${msg}` : msg);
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

    <div v-else-if="loadError" class="settings-container">
      <VAlert type="error" title="加载配置失败" :closable="false">
        <template #description>{{ loadError }}</template>
      </VAlert>
      <div class="form-actions">
        <VButton type="secondary" @click="loadData">重新加载</VButton>
      </div>
    </div>

    <div v-else class="settings-container">
      <!-- 常规配置分区 -->
      <section class="settings-section">
        <div class="section-header">
          <div>
            <h3 class="section-title">百度网盘存储配置</h3>
            <p class="section-desc">
              百度网盘开放平台 REST API 直连，支持 4MB 流式分片上传与远端清理。
              <a
                href="https://pan.baidu.com/union/console/applist"
                target="_blank"
                rel="noopener noreferrer"
                class="external-link"
              >
                前往开放平台 ↗
              </a>
            </p>
          </div>
        </div>

        <div class="form-stack">
          <div class="switch-field">
            <div class="switch-field-info">
              <label class="field-label">启用自动上传</label>
              <span class="field-hint">开启后，自动备份打包完成将自动上传至百度网盘</span>
            </div>
            <VSwitch v-model="form.enabled" />
          </div>

          <div class="form-item">
            <label class="field-label">
              AppKey <span class="required-mark">*</span>
            </label>
            <input
              v-model="form.appKey"
              type="text"
              class="field-input"
              placeholder="请输入百度网盘开放平台应用 AppKey"
            />
          </div>

          <div class="form-item">
            <label class="field-label">
              SecretKey <span class="required-mark">*</span>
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
            <label class="field-label">
              开放平台应用名称（appName）<span class="required-mark">*</span>
            </label>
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
            <span class="field-hint path-preview">
              实际上传路径：<code class="path-code">{{ previewRemotePath }}</code>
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

        </div>

        <div class="form-actions">
          <VButton type="secondary" :loading="saving" @click="handleSaveConfig">
            保存配置
          </VButton>
          <span v-if="hasUnsavedChanges" class="unsaved-tip">有未保存的配置变更</span>
        </div>
      </section>

      <!-- OAuth 授权与连通性分区 -->
      <section class="settings-section section-divider">
        <div class="section-header">
          <div>
            <h3 class="section-title">OAuth 2.0 授权与连通性测试</h3>
            <p class="section-desc">
              动态 Token 托管在 Halo 内部 Secret 中并自动续期，无需手动维护。
            </p>
          </div>
          <VTag :theme="authStatus?.authorized ? 'primary' : 'default'">
            {{ authStatus?.authorized ? "已授权" : "未授权" }}
          </VTag>
        </div>

        <div v-if="hasUnsavedChanges" class="unsaved-banner">
          上方存储配置存在未保存的修改，请先点击「保存配置」再进行授权或测试连接。
        </div>

        <!-- 已授权态：状态摘要 + 直接操作栏 -->
        <template v-if="authStatus?.authorized">
          <div class="status-box">
            <div class="status-row">
              <span class="status-key">当前状态：</span>
              <span>已完成 OAuth 授权</span>
            </div>
            <div class="status-row">
              <span class="status-key">Access Token 摘要：</span>
              <code>{{ authStatus.maskedAccessToken || "-" }}</code>
            </div>
            <div class="status-row">
              <span class="status-key">Token 到期时间：</span>
              <span>{{ formatDateTime(authStatus.expiresAt) }}</span>
            </div>
            <div class="status-row">
              <span class="status-key">最近更新时间：</span>
              <span>{{ formatDateTime(authStatus.updatedAt) }}</span>
            </div>
          </div>

          <div class="oauth-action-bar">
            <VButton
              type="secondary"
              :disabled="!canTestConnection"
              :loading="testingConnection"
              @click="handleTestConnection(false)"
            >
              测试连接
            </VButton>
            <VButton
              type="default"
              @click="showReauthPanel = !showReauthPanel"
            >
              {{ showReauthPanel ? "收起重新授权" : "重新授权" }}
            </VButton>
          </div>
        </template>

        <!-- 未授权态：简洁提示 -->
        <div v-else class="status-box-empty">
          <div class="status-empty-text">
            <span class="status-key">当前状态：</span>
            <span>尚未绑定动态 Token，请完成下方 OAuth 授权</span>
          </div>
        </div>

        <!-- 连通性测试结果 -->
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

        <!-- 授权引导面板：未授权默认展开，已授权默认收起（点击「重新授权」展开） -->
        <div v-if="showAuthPanel" class="auth-panel">
          <div class="auth-panel-row">
            <div class="auth-row-header">
              <span class="auth-row-title">获取授权码（oob 模式）</span>
              <span v-if="!hasSavedCredentials" class="field-hint">
                请先在上方填写并保存 AppKey / SecretKey
              </span>
            </div>
            <VSpace>
              <VButton
                type="secondary"
                :disabled="!canStartAuth"
                :loading="openingAuthUrl"
                @click="handleOpenBaiduAuth"
              >
                <template #icon>
                  <IconExternalLinkLine class="button-svg-icon" />
                </template>
                前往百度授权
              </VButton>
              <VButton
                type="default"
                :disabled="!canStartAuth"
                :loading="copyingAuthUrl"
                @click="handleCopyAuthUrl"
              >
                <template #icon>
                  <IconClipboardLine class="button-svg-icon" />
                </template>
                复制链接
              </VButton>
            </VSpace>
          </div>

          <div class="auth-panel-row">
            <span class="auth-row-title">回填授权码并验证</span>
            <div class="code-row">
              <input
                v-model="authCode"
                type="text"
                autocomplete="off"
                class="field-input"
                :disabled="!canStartAuth || bindingCode"
                placeholder="粘贴百度网盘返回的授权码（code）或回调链接"
                @keyup.enter="handleBindAuthCode"
              />
              <VButton
                type="secondary"
                class="shrink-btn"
                :disabled="!canStartAuth || !authCode.trim()"
                :loading="bindingCode"
                @click="handleBindAuthCode"
              >
                绑定并测试
              </VButton>
            </div>
            <span class="field-hint">
              绑定成功后将自动执行一次连通性测试，验证账号与目标目录权限。
            </span>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.baidu-tab {
  padding: 20px 24px;
}

.settings-container {
  max-width: 600px;
}

.settings-section {
  display: flex;
  flex-direction: column;
}

.section-divider {
  margin-top: 28px;
  padding-top: 24px;
  border-top: 1px solid #e5e7eb;
}

.section-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding-bottom: 14px;
  margin-bottom: 18px;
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
  line-height: 1.55;
}

.external-link {
  margin-left: 4px;
  color: #2563eb;
  text-decoration: none;
  white-space: nowrap;

  &:hover {
    text-decoration: underline;
  }
}

.form-stack {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.switch-field {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 14px;
  background: #f9fafb;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
}

.switch-field-info {
  display: flex;
  flex-direction: column;
  gap: 2px;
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

.required-mark {
  color: #dc2626;
  margin-left: 2px;
}

.secret-badge {
  margin-left: 6px;
  font-size: 12px;
  font-weight: 400;
  color: #059669;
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
  &:hover:not(:disabled) {
    border-color: #9ca3af;
  }

  &:focus {
    outline: none;
    border-color: #111827;
    box-shadow: 0 0 0 2px rgba(17, 24, 39, 0.08);
  }

  &:disabled {
    background: #f3f4f6;
    color: #9ca3af;
    cursor: not-allowed;
  }
}

.select-dropdown {
  width: 100%;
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

.path-preview {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}

.path-code {
  padding: 1px 6px;
  border-radius: 4px;
  background: #f3f4f6;
  color: #1f2937;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.form-actions {
  margin-top: 20px;
  display: flex;
  align-items: center;
  gap: 12px;
}

.unsaved-tip {
  font-size: 12px;
  color: #d97706;
}

.unsaved-banner {
  margin-bottom: 14px;
  padding: 8px 12px;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
  font-size: 12px;
  color: #92400e;
  line-height: 1.5;
}

.status-box {
  background: #f9fafb;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 12px 14px;
  margin-bottom: 14px;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 16px;
  font-size: 13px;
  color: #374151;
}

.status-box-empty {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  background: #f9fafb;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 10px 14px;
  margin-bottom: 14px;
  font-size: 13px;
  color: #4b5563;
  line-height: 1.5;
}

.status-empty-text {
  min-width: 0;
}

.status-row {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.status-key {
  color: #6b7280;
}

.oauth-action-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.auth-panel {
  margin-top: 14px;
  padding: 14px 16px;
  background: #f9fafb;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.auth-panel-row {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.auth-row-header {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.auth-row-title {
  font-size: 13px;
  font-weight: 600;
  color: #1f2937;
}

.button-svg-icon {
  width: 100%;
  height: 100%;
}

.code-row {
  display: flex;
  gap: 10px;
  align-items: center;
}

.shrink-btn {
  flex-shrink: 0;
}

.test-result {
  margin-top: 14px;
}

@media (max-width: 640px) {
  .status-box {
    grid-template-columns: 1fr;
  }

  .status-box-empty {
    flex-direction: column;
    align-items: flex-start;
  }
}
</style>
