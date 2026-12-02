package syswin

import (
	"fmt"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestSingleInstanceMutexConflictDetection(t *testing.T) {
	mutexName := fmt.Sprintf(`Local\QuestLinkCastTestMutex_%d`, time.Now().UnixNano())
	lock1, already1, err := AcquireSingleInstance(mutexName)
	if err != nil {
		t.Fatalf("first AcquireSingleInstance failed: %v", err)
	}
	if already1 || lock1 == nil {
		t.Fatalf("expected first instance lock to succeed, already=%v lock=%v", already1, lock1)
	}
	defer func() { _ = lock1.Release() }()

	if runtime.GOOS == "windows" {
		lock2, already2, err := AcquireSingleInstance(mutexName)
		if err != nil {
			t.Fatalf("second AcquireSingleInstance returned unexpected error: %v", err)
		}
		if !already2 || lock2 != nil {
			t.Fatalf("expected second AcquireSingleInstance to detect conflict, already=%v lock=%v", already2, lock2)
		}

		// After releasing first lock, a new acquire should succeed cleanly
		if err := lock1.Release(); err != nil {
			t.Fatalf("Release failed: %v", err)
		}
		lock3, already3, err := AcquireSingleInstance(mutexName)
		if err != nil || already3 || lock3 == nil {
			t.Fatalf("expected re-acquire after release to succeed, already=%v err=%v", already3, err)
		}
		_ = lock3.Release()
	}
}

func TestFirewallCommandsAndAutoStartFormatting(t *testing.T) {
	cmds := FormatFirewallCommands(18765, 18766)
	if len(cmds) != 2 {
		t.Fatalf("expected 2 firewall commands, got %d", len(cmds))
	}
	if !strings.Contains(cmds[0], "protocol=TCP localport=18765") {
		t.Fatalf("unexpected TCP firewall command: %s", cmds[0])
	}
	if !strings.Contains(cmds[1], "protocol=UDP localport=18766") {
		t.Fatalf("unexpected UDP firewall command: %s", cmds[1])
	}

	script := FormatFirewallScript(19000, 19001)
	if !strings.Contains(script, "19000") || !strings.Contains(script, "19001") {
		t.Fatalf("unexpected custom firewall script: %s", script)
	}

	autoCmd := FormatAutoStartCommand(`C:\Program Files\QuestLinkCast\questcast-desktop.exe`)
	if !strings.HasPrefix(autoCmd, `"`) || !strings.HasSuffix(autoCmd, `--no-open`) {
		t.Fatalf("unexpected autostart command format: %s", autoCmd)
	}
	if !strings.Contains(autoCmd, "questcast-desktop.exe") {
		t.Fatalf("autostart command missing exe name: %s", autoCmd)
	}

	info := BuildSystemInfo(18765, 18766, `C:\App\questcast-desktop.exe`, false, true, true)
	if info.HTTPPort != 18765 || info.DiscoveryPort != 18766 || !info.TrayActive || !info.SingleInstance || len(info.FirewallCommands) != 2 {
		t.Fatalf("unexpected BuildSystemInfo: %+v", info)
	}
}
