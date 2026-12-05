package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/metacubex/mihomo/config"
	Const "github.com/metacubex/mihomo/constant"
)

// 内置「免流」配置必须能走完与导入校验一致的生产链：
// readProfileConfig → compileRaw → ParseRawConfigWithValidation（url="" 跳过 provider 预取）。
// 曾因上游 VPN-only 对 listeners/tunnels 硬拒绝而整体导入静默失败（模板携带 ROOT 时代的 ebpf-in），
// compileRaw 现在改为剥离并记日志——本测试防止该回归。
func TestBuiltinMianliuParse(t *testing.T) {
	const rel = "../../../res/raw/builtin_mianliu.yaml"
	content, err := os.ReadFile(rel)
	if err != nil {
		t.Skipf("builtin mianliu yaml not found: %v", err)
	}
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "config.yaml"), content, 0o600); err != nil {
		t.Fatal(err)
	}
	raw, err := readProfileConfig(filepath.Join(dir, "config.yaml"), "")
	if err != nil {
		t.Fatalf("readProfileConfig: %v", err)
	}
	// 生产链路 runFetchAndValid 在 compileRaw 前设置 homeDir；测试同样对齐
	previousHome := Const.Path.HomeDir()
	Const.SetHomeDir(dir)
	t.Cleanup(func() { resetProfileCache(); Const.SetHomeDir(previousHome) })
	rawCfg, err := compileRaw(raw, nil, dir)
	if err != nil {
		t.Fatalf("compileRaw: %v", err)
	}
	if _, err := config.ParseRawConfigWithValidation(rawCfg, func(c *config.Config) error {
		defer destroyProviders(c)
		return nil // url="" 场景：编辑器保存 / 文件导入只做内存语法/结构校验
	}); err != nil {
		t.Fatalf("ParseRawConfigWithValidation: %v", err)
	}
}
