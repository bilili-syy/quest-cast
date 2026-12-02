//go:build windows

package input

import (
	"runtime"
	"testing"
	"unsafe"
)

func TestWindowsInputStructSizesAndMetrics(t *testing.T) {
	mouseSize := unsafe.Sizeof(winMouseInput{})
	keybdSize := unsafe.Sizeof(winKeybdInput{})
	if mouseSize != keybdSize {
		t.Fatalf("winMouseInput size (%d) != winKeybdInput size (%d)", mouseSize, keybdSize)
	}

	switch runtime.GOARCH {
	case "amd64", "arm64":
		if mouseSize != 40 {
			t.Fatalf("expected Win32 INPUT size 40 on %s, got %d", runtime.GOARCH, mouseSize)
		}
	case "386", "arm":
		if mouseSize != 28 {
			t.Fatalf("expected Win32 INPUT size 28 on %s, got %d", runtime.GOARCH, mouseSize)
		}
	}

	w, h := VirtualDesktopSize()
	if w <= 0 || h <= 0 {
		t.Logf("VirtualDesktopSize returned (%d, %d) in headless session", w, h)
	}
}
