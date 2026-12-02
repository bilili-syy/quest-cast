package syswin

import (
	"fmt"
	"path/filepath"
	"runtime"
	"strings"
)

const (
	// DefaultSingleInstanceMutex is the Win32 named mutex used to prevent duplicate desktop instances.
	DefaultSingleInstanceMutex = `Local\QuestLinkCastDesktopSingleInstance`
	// AutoStartValueName is the HKCU Run registry value name.
	AutoStartValueName = "QuestLinkCast"
)

// SystemInfo summarizes local OS integration status and Windows firewall guidance.
type SystemInfo struct {
	OS               string   `json:"os"`
	Arch             string   `json:"arch"`
	AutoStart        bool     `json:"autoStart"`
	AutoStartCommand string   `json:"autoStartCommand"`
	TrayActive       bool     `json:"trayActive"`
	SingleInstance   bool     `json:"singleInstance"`
	HTTPPort         int      `json:"httpPort"`
	DiscoveryPort    int      `json:"discoveryPort"`
	FirewallCommands []string `json:"firewallCommands"`
	FirewallScript   string   `json:"firewallScript"`
}

// FormatAutoStartCommand formats the HKCU Run registry command line for exePath.
func FormatAutoStartCommand(exePath string) string {
	cleaned := strings.TrimSpace(exePath)
	if cleaned == "" {
		return ""
	}
	cleaned = filepath.Clean(cleaned)
	// Strip surrounding quotes if already quoted before re-quoting safely.
	cleaned = strings.Trim(cleaned, `"`)
	return fmt.Sprintf(`"%s" --no-open`, cleaned)
}

// FormatFirewallCommands generates copyable Windows netsh commands allowing QuestLinkCast
// HTTP/WS TCP traffic and UDP LAN discovery traffic on private networks.
func FormatFirewallCommands(httpPort, discoveryPort int) []string {
	if httpPort <= 0 {
		httpPort = 18765
	}
	if discoveryPort <= 0 {
		discoveryPort = 18766
	}
	return []string{
		fmt.Sprintf(`netsh advfirewall firewall add rule name="QuestLinkCast TCP %d" dir=in action=allow protocol=TCP localport=%d profile=private`, httpPort, httpPort),
		fmt.Sprintf(`netsh advfirewall firewall add rule name="QuestLinkCast UDP %d" dir=in action=allow protocol=UDP localport=%d profile=private`, discoveryPort, discoveryPort),
	}
}

// FormatFirewallScript joins FormatFirewallCommands into a single copyable block.
func FormatFirewallScript(httpPort, discoveryPort int) string {
	return strings.Join(FormatFirewallCommands(httpPort, discoveryPort), "\n")
}

// BuildSystemInfo constructs a SystemInfo snapshot for /api/admin/system.
func BuildSystemInfo(httpPort, discoveryPort int, exePath string, autoStart, trayActive, singleInstance bool) SystemInfo {
	cmds := FormatFirewallCommands(httpPort, discoveryPort)
	return SystemInfo{
		OS:               runtime.GOOS,
		Arch:             runtime.GOARCH,
		AutoStart:        autoStart,
		AutoStartCommand: FormatAutoStartCommand(exePath),
		TrayActive:       trayActive,
		SingleInstance:   singleInstance,
		HTTPPort:         httpPort,
		DiscoveryPort:    discoveryPort,
		FirewallCommands: cmds,
		FirewallScript:   strings.Join(cmds, "\n"),
	}
}
