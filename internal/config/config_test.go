package config

import "testing"

// TestTranscodeDefaults 验证未设置环境变量时保持上游默认行为（并发按核数自动、串行关闭、x264 默认参数）。
func TestTranscodeDefaults(t *testing.T) {
	for _, k := range []string{"TRANSCODE_CONCURRENCY", "X264_PRESET", "X264_CRF", "X264_THREADS", "TRANSCODE_SERIAL", "MEMORY_LIMIT_MB"} {
		t.Setenv(k, "")
	}
	c := Load()
	c.Resolve()
	if c.TranscodeConcurrency < 1 {
		t.Fatalf("default concurrency should be auto(>=1), got %d", c.TranscodeConcurrency)
	}
	if c.X264Preset != "veryfast" || c.X264CRF != "20" || c.X264Threads != 0 {
		t.Fatalf("unexpected x264 defaults: %+v", c)
	}
	if c.TranscodeSerial || c.MemoryLimitMB != 0 {
		t.Fatalf("unexpected serial/memory defaults: %+v", c)
	}
}

// TestTranscodeOverrides 验证 armv7 低功耗参数可通过环境变量覆盖。
func TestTranscodeOverrides(t *testing.T) {
	t.Setenv("TRANSCODE_CONCURRENCY", "1")
	t.Setenv("X264_PRESET", "superfast")
	t.Setenv("X264_CRF", "23")
	t.Setenv("X264_THREADS", "1")
	t.Setenv("TRANSCODE_SERIAL", "1")
	t.Setenv("MEMORY_LIMIT_MB", "160")
	c := Load()
	c.Resolve()
	if c.TranscodeConcurrency != 1 || c.X264Preset != "superfast" || c.X264CRF != "23" || c.X264Threads != 1 || !c.TranscodeSerial || c.MemoryLimitMB != 160 {
		t.Fatalf("overrides not applied: %+v", c)
	}
}
