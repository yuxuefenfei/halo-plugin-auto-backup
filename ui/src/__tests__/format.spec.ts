import { describe, expect, it } from "vitest";
import { extractAuthCode, formatBytes, formatDateTime, formatDuration } from "@/utils/format";

describe("format utils", () => {
  it("extractAuthCode handles raw codes, query urls, hash urls, and blanks", () => {
    expect(extractAuthCode("  raw-code-123  ")).toBe("raw-code-123");
    expect(extractAuthCode("https://example.com/callback?code=abc123&state=1")).toBe("abc123");
    expect(extractAuthCode("https://example.com/#code=abc%2B123")).toBe("abc+123");
    expect(extractAuthCode("   ")).toBe("");
  });

  it("formatBytes formats zero, bytes, KB, and MB", () => {
    expect(formatBytes(0)).toBe("0 B");
    expect(formatBytes(null)).toBe("0 B");
    expect(formatBytes(512)).toBe("512 B");
    expect(formatBytes(1024)).toBe("1.00 KB");
    expect(formatBytes(2 * 1024 * 1024)).toBe("2.00 MB");
  });

  it("formatDuration formats null, milliseconds, and seconds", () => {
    expect(formatDuration(null)).toBe("-");
    expect(formatDuration(undefined)).toBe("-");
    expect(formatDuration(450)).toBe("450 ms");
    expect(formatDuration(1250)).toBe("1.25 s");
  });

  it("formatDateTime handles empty, invalid, and valid ISO timestamps", () => {
    expect(formatDateTime(null)).toBe("-");
    expect(formatDateTime("")).toBe("-");
    expect(formatDateTime("not-a-date")).toBe("not-a-date");
    expect(formatDateTime("2026-12-23T08:00:00Z")).toContain("2026");
  });
});
