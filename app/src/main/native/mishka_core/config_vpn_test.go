package main

import (
	"testing"

	Const "github.com/metacubex/mihomo/constant"
)

// VPN-only：compileRaw 剥离 ROOT 时代的 listeners/tunnels（记日志），而不是整体拒绝配置——
// 硬拒绝曾让内置免流模板（携带 ebpf-in listener）连导入校验都过不了，订阅静默消失。
func TestVPNConfigStripsUnsupportedInbounds(t *testing.T) {
	for _, tt := range []struct {
		name     string
		profile  string
		override string
	}{
		{"listeners and tunnels", `listeners:
  - {name: office, type: http, port: 9000}
  - {name: guest, type: socks, port: 9001}
tunnels:
  - tcp,127.0.0.1:8443,example.org:443
`, ""},
		{"unnamed listener", "listeners: [{type: http, port: 8080}]", ""},
		{"merged override", "rules: []", `{"tunnels":[{"address":"127.0.0.1:8080","target":"example.org:80"}]}`},
	} {
		t.Run(tt.name, func(t *testing.T) {
			dir := t.TempDir()
			previousHome := Const.Path.HomeDir()
			Const.SetHomeDir(dir)
			t.Cleanup(func() { resetProfileCache(); Const.SetHomeDir(previousHome) })
			rawCfg, err := compileRaw([]byte(tt.profile), []byte(tt.override), dir)
			if err != nil {
				t.Fatalf("listeners/tunnels must be stripped, not rejected: %v", err)
			}
			if len(rawCfg.Listeners) != 0 || len(rawCfg.Tunnels) != 0 {
				t.Fatalf("listeners/tunnels not stripped: %d/%d", len(rawCfg.Listeners), len(rawCfg.Tunnels))
			}
		})
	}
}
