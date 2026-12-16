import { type BackupTab, type PluginTab, definePlugin } from "@halo-dev/console-shared";
import { markRaw } from "vue";
import AutoBackupView from "@/views/AutoBackupView.vue";
import BaiduNetdiskTab from "@/views/BaiduNetdiskTab.vue";

export default definePlugin({
  components: {},
  routes: [],
  extensionPoints: {
    "backup:tabs:create": (): BackupTab[] | Promise<BackupTab[]> => {
      return [
        {
          id: "autoBackup",
          label: "自动备份",
          component: markRaw(AutoBackupView),
          permissions: ["plugin:auto-backup:manage"],
        },
      ];
    },
    "plugin:self:tabs:create": (): PluginTab[] | Promise<PluginTab[]> => {
      return [
        {
          id: "baiduNetdisk",
          label: "百度网盘",
          component: markRaw(BaiduNetdiskTab),
          permissions: ["plugin:auto-backup:manage"],
        },
      ];
    },
  },
});
