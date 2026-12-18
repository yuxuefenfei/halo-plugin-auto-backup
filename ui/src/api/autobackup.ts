import axios from "axios";

const API_BASE = "/apis/autobackup.wangwenzhu.cn/v1alpha1";
export const UPLOAD_EVENTS_URL = `${API_BASE}/upload-logs/events`;

export type StorageChannelType = "BAIDU_NETDISK";
export type UploadStatus = "PENDING" | "UPLOADING" | "SUCCESS" | "FAILED";
export type RetentionMode = "NONE" | "COUNT" | "DAYS";

export interface BaseAutoBackupConfig {
  timeUnit: "HOUR" | "DAY";
  interval: number;
  maxBackupCount: number;
  maxUploadLogCount: number;
}

export interface MaskedBaiduConfig {
  enabled: boolean;
  appKey: string;
  hasSecretKey: boolean;
  maskedSecretKey: string;
  appName: string;
  remoteDir: string;
  retentionMode: RetentionMode;
  retentionCount: number;
  retentionDays: number;
  hasFallbackRefreshToken: boolean;
  maskedFallbackRefreshToken: string;
}

export interface UpdateBaiduConfigRequest {
  enabled: boolean;
  appKey: string;
  secretKey?: string;
  clearSecretKey?: boolean;
  appName: string;
  remoteDir: string;
  retentionMode: RetentionMode;
  retentionCount: number;
  retentionDays: number;
  fallbackRefreshToken?: string;
  clearFallbackRefreshToken?: boolean;
}

export interface BaiduAuthStatus {
  authorized: boolean;
  expiresAt?: string | null;
  updatedAt?: string | null;
  hasFallbackRefreshToken: boolean;
  maskedAccessToken: string;
}

export interface ConnectionTestResult {
  success: boolean;
  message: string;
  remoteDirectory: string;
  accountInfo: string;
}

export interface UploadProgress {
  stage: string;
  completedParts: number;
  totalParts: number;
  uploadedBytes: number;
  totalBytes: number;
  percent: number;
  message: string;
}

export interface UploadStreamEvent {
  type: "CREATED" | "PROGRESS" | "COMPLETED";
  logName: string;
  status: UploadStatus;
  progress?: UploadProgress | null;
  timestamp?: string;
}

export interface UploadLogItem {
  name: string;
  batchId: string;
  backupName: string;
  backupFilename: string;
  fileSize: number;
  channel: StorageChannelType;
  channelDisplayName: string;
  remotePath?: string | null;
  status: UploadStatus;
  retryCount: number;
  startedAt?: string | null;
  finishedAt?: string | null;
  durationMs?: number | null;
  errorCode?: string | null;
  errorMessage?: string | null;
  cleanedRemoteCount: number;
  localFileExists: boolean;
  progress?: UploadProgress | null;
}

export interface ListResult<T> {
  page: number;
  size: number;
  total: number;
  items: T[];
}

export interface TriggerBackupResponse {
  backupName: string;
  message: string;
}

export async function getBaseConfig(): Promise<BaseAutoBackupConfig> {
  const { data } = await axios.get<BaseAutoBackupConfig>(`${API_BASE}/base-config`);
  return data;
}

export async function updateBaseConfig(
  payload: BaseAutoBackupConfig
): Promise<BaseAutoBackupConfig> {
  const { data } = await axios.put<BaseAutoBackupConfig>(`${API_BASE}/base-config`, payload);
  return data;
}

export async function getBaiduConfig(): Promise<MaskedBaiduConfig> {
  const { data } = await axios.get<MaskedBaiduConfig>(`${API_BASE}/baidu-netdisk/config`);
  return data;
}

export async function updateBaiduConfig(
  payload: UpdateBaiduConfigRequest
): Promise<MaskedBaiduConfig> {
  const { data } = await axios.put<MaskedBaiduConfig>(`${API_BASE}/baidu-netdisk/config`, payload);
  return data;
}

export async function getBaiduAuthUrl(appKey?: string): Promise<string> {
  const { data } = await axios.get<{ authorizeUrl: string }>(`${API_BASE}/baidu-netdisk/auth-url`, {
    params: appKey ? { appKey } : undefined,
  });
  return data.authorizeUrl;
}

export async function exchangeBaiduAuthCode(code: string): Promise<BaiduAuthStatus> {
  const { data } = await axios.post<BaiduAuthStatus>(`${API_BASE}/baidu-netdisk/auth-code`, {
    code,
  });
  return data;
}

export async function getBaiduAuthStatus(): Promise<BaiduAuthStatus> {
  const { data } = await axios.get<BaiduAuthStatus>(`${API_BASE}/baidu-netdisk/auth-status`);
  return data;
}

export async function testBaiduConnection(): Promise<ConnectionTestResult> {
  const { data } = await axios.post<ConnectionTestResult>(
    `${API_BASE}/baidu-netdisk/test-connection`
  );
  return data;
}

export async function listUploadLogs(params: {
  page: number;
  size: number;
  channel?: string;
  status?: string;
}): Promise<ListResult<UploadLogItem>> {
  const query: Record<string, string | number> = {
    page: params.page,
    size: params.size,
  };
  if (params.channel) {
    query.channel = params.channel;
  }
  if (params.status) {
    query.status = params.status;
  }
  const { data } = await axios.get<ListResult<UploadLogItem>>(`${API_BASE}/upload-logs`, {
    params: query,
  });
  return data;
}

export async function retryUploadLog(name: string): Promise<UploadLogItem> {
  const { data } = await axios.post<UploadLogItem>(
    `${API_BASE}/upload-logs/${encodeURIComponent(name)}/retry`
  );
  return data;
}

export async function triggerBackupAndUpload(): Promise<TriggerBackupResponse> {
  const { data } = await axios.post<TriggerBackupResponse>(`${API_BASE}/backup-and-upload`);
  return data;
}

export function extractErrorMessage(err: unknown, fallback = "操作失败，请稍后重试"): string {
  if (axios.isAxiosError(err)) {
    const data = err.response?.data as { message?: string; detail?: string } | undefined;
    if (data?.message) {
      return data.message;
    }
    if (data?.detail) {
      return data.detail;
    }
    if (err.message) {
      return err.message;
    }
  } else if (err instanceof Error && err.message) {
    return err.message;
  }
  return fallback;
}
