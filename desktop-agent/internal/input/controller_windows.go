//go:build windows

package input

import (
	"fmt"
	"math"
	"syscall"
	"time"
	"unicode/utf16"
	"unsafe"

	"questcast-desktop/internal/protocol"
)

const (
	inputMouseType    uint32 = 0
	inputKeyboardType uint32 = 1

	mouseEventfMove        uint32 = 0x0001
	mouseEventfLeftDown    uint32 = 0x0002
	mouseEventfLeftUp      uint32 = 0x0004
	mouseEventfRightDown   uint32 = 0x0008
	mouseEventfRightUp     uint32 = 0x0010
	mouseEventfMiddleDown  uint32 = 0x0020
	mouseEventfMiddleUp    uint32 = 0x0040
	mouseEventfWheel       uint32 = 0x0800
	mouseEventfHWheel      uint32 = 0x1000
	mouseEventfVirtualDesk uint32 = 0x4000
	mouseEventfAbsolute    uint32 = 0x8000

	keyEventfKeyUp   uint32 = 0x0002
	keyEventfUnicode uint32 = 0x0004

	smCXScreen        uintptr = 0
	smCYScreen        uintptr = 1
	smCXVirtualScreen uintptr = 78
	smCYVirtualScreen uintptr = 79

	// Win32 Virtual Key codes
	vkTab         uint16 = 0x09
	vkReturn      uint16 = 0x0D
	vkEscape      uint16 = 0x1B
	vkLeft        uint16 = 0x25
	vkUp          uint16 = 0x26
	vkRight       uint16 = 0x27
	vkDown        uint16 = 0x28
	vkLWin        uint16 = 0x5B
	vkBrowserBack uint16 = 0xA6
	vkVolumeDown  uint16 = 0xAE
	vkVolumeUp    uint16 = 0xAF
)

var (
	user32DLL           = syscall.NewLazyDLL("user32.dll")
	procSendInput       = user32DLL.NewProc("SendInput")
	procGetSystemMetric = user32DLL.NewProc("GetSystemMetrics")
)

type mouseInput struct {
	dx          int32
	dy          int32
	mouseData   uint32
	dwFlags     uint32
	time        uint32
	dwExtraInfo uintptr
}

type keybdInput struct {
	wVk         uint16
	wScan       uint16
	dwFlags     uint32
	time        uint32
	dwExtraInfo uintptr
	pad         uint64 // matches MOUSEINPUT union size on both amd64 (40B) and 386 (28B)
}

type winMouseInput struct {
	inputType uint32
	mi        mouseInput
}

type winKeybdInput struct {
	inputType uint32
	ki        keybdInput
}

type windowsBackend struct{}

func newPlatformBackend() Backend {
	return &windowsBackend{}
}

// VirtualDesktopSize queries Windows virtual screen dimensions via GetSystemMetrics.
func VirtualDesktopSize() (int, int) {
	w, _, _ := procGetSystemMetric.Call(smCXVirtualScreen)
	h, _, _ := procGetSystemMetric.Call(smCYVirtualScreen)
	if w == 0 || h == 0 {
		w, _, _ = procGetSystemMetric.Call(smCXScreen)
		h, _, _ = procGetSystemMetric.Call(smCYScreen)
	}
	return int(w), int(h)
}

func sendMouseInputs(inputs ...winMouseInput) error {
	if len(inputs) == 0 {
		return nil
	}
	ret, _, err := procSendInput.Call(
		uintptr(len(inputs)),
		uintptr(unsafe.Pointer(&inputs[0])),
		unsafe.Sizeof(inputs[0]),
	)
	if ret == 0 {
		return fmt.Errorf("win32 SendInput(mouse) failed: %w", err)
	}
	return nil
}

func sendKeybdInputs(inputs ...winKeybdInput) error {
	if len(inputs) == 0 {
		return nil
	}
	ret, _, err := procSendInput.Call(
		uintptr(len(inputs)),
		uintptr(unsafe.Pointer(&inputs[0])),
		unsafe.Sizeof(inputs[0]),
	)
	if ret == 0 {
		return fmt.Errorf("win32 SendInput(keybd) failed: %w", err)
	}
	return nil
}

func buttonFlags(button string) (down uint32, up uint32) {
	switch button {
	case protocol.ButtonRight:
		return mouseEventfRightDown, mouseEventfRightUp
	case protocol.ButtonMiddle:
		return mouseEventfMiddleDown, mouseEventfMiddleUp
	default:
		return mouseEventfLeftDown, mouseEventfLeftUp
	}
}

func makeAbsMouseMove(nx, ny float64, extraFlags uint32) winMouseInput {
	x, y := protocol.NormalizedToAbsoluteWin32(nx, ny)
	return winMouseInput{
		inputType: inputMouseType,
		mi: mouseInput{
			dx:      x,
			dy:      y,
			dwFlags: mouseEventfMove | mouseEventfAbsolute | mouseEventfVirtualDesk | extraFlags,
		},
	}
}

func (b *windowsBackend) ReleaseButtons(buttons ...string) error {
	if len(buttons) == 0 {
		return nil
	}
	inputs := make([]winMouseInput, 0, len(buttons))
	for _, btn := range buttons {
		_, up := buttonFlags(normalizeMouseButton(btn))
		inputs = append(inputs, winMouseInput{
			inputType: inputMouseType,
			mi: mouseInput{
				dwFlags: up,
			},
		})
	}
	return sendMouseInputs(inputs...)
}

func (b *windowsBackend) Execute(ev protocol.ControlInputPayload) error {
	switch ev.Action {
	case protocol.ActionPointerMove:
		return sendMouseInputs(makeAbsMouseMove(ev.NX, ev.NY, 0))

	case protocol.ActionPointerDown:
		down, _ := buttonFlags(ev.Button)
		return sendMouseInputs(makeAbsMouseMove(ev.NX, ev.NY, down))

	case protocol.ActionPointerUp:
		_, up := buttonFlags(ev.Button)
		return sendMouseInputs(makeAbsMouseMove(ev.NX, ev.NY, up))

	case protocol.ActionTap:
		down, up := buttonFlags(ev.Button)
		return sendMouseInputs(
			makeAbsMouseMove(ev.NX, ev.NY, 0),
			makeAbsMouseMove(ev.NX, ev.NY, down),
			makeAbsMouseMove(ev.NX, ev.NY, up),
		)

	case protocol.ActionLongPress:
		down, up := buttonFlags(ev.Button)
		durMs := ev.DurationMs
		if durMs <= 0 {
			durMs = 550
		}
		if durMs < 100 {
			durMs = 100
		} else if durMs > 2000 {
			durMs = 2000
		}
		if err := sendMouseInputs(makeAbsMouseMove(ev.NX, ev.NY, down)); err != nil {
			return err
		}
		time.Sleep(time.Duration(durMs) * time.Millisecond)
		return sendMouseInputs(makeAbsMouseMove(ev.NX, ev.NY, up))

	case protocol.ActionSwipe:
		down, up := buttonFlags(ev.Button)
		durMs := ev.DurationMs
		if durMs <= 0 {
			durMs = 220
		}
		if durMs < 40 {
			durMs = 40
		} else if durMs > 1500 {
			durMs = 1500
		}
		if err := sendMouseInputs(makeAbsMouseMove(ev.NX, ev.NY, down)); err != nil {
			return err
		}
		const steps = 8
		stepDelay := time.Duration(durMs/steps) * time.Millisecond
		for i := 1; i <= steps; i++ {
			t := float64(i) / float64(steps)
			cx := ev.NX + (ev.NX2-ev.NX)*t
			cy := ev.NY + (ev.NY2-ev.NY)*t
			time.Sleep(stepDelay)
			if err := sendMouseInputs(makeAbsMouseMove(cx, cy, 0)); err != nil {
				return err
			}
		}
		return sendMouseInputs(makeAbsMouseMove(ev.NX2, ev.NY2, up))

	case protocol.ActionScroll:
		var inputs []winMouseInput
		if ev.NX > 0 || ev.NY > 0 {
			inputs = append(inputs, makeAbsMouseMove(ev.NX, ev.NY, 0))
		}
		if ev.DeltaY != 0 {
			delta := clampWheelDelta(ev.DeltaY)
			inputs = append(inputs, winMouseInput{
				inputType: inputMouseType,
				mi: mouseInput{
					mouseData: uint32(int32(delta)),
					dwFlags:   mouseEventfWheel,
				},
			})
		}
		if ev.DeltaX != 0 {
			delta := clampWheelDelta(ev.DeltaX)
			inputs = append(inputs, winMouseInput{
				inputType: inputMouseType,
				mi: mouseInput{
					mouseData: uint32(int32(delta)),
					dwFlags:   mouseEventfHWheel,
				},
			})
		}
		return sendMouseInputs(inputs...)

	case protocol.ActionKeyEvent:
		return b.sendKeyEvent(ev.KeyCode)

	case protocol.ActionTextInput:
		return b.sendUnicodeText(ev.Text)

	default:
		return fmt.Errorf("%w: %q", ErrUnsupportedAction, ev.Action)
	}
}

func clampWheelDelta(v float64) int32 {
	if math.IsNaN(v) {
		return 0
	}
	if v > 1200 {
		v = 1200
	} else if v < -1200 {
		v = -1200
	}
	return int32(math.Round(v))
}

func (b *windowsBackend) sendKeyEvent(keyCode string) error {
	switch keyCode {
	case "RECENTS":
		// Win + Tab opens Windows Task View (Recents).
		return sendKeybdInputs(
			winKeybdInput{inputType: inputKeyboardType, ki: keybdInput{wVk: vkLWin}},
			winKeybdInput{inputType: inputKeyboardType, ki: keybdInput{wVk: vkTab}},
			winKeybdInput{inputType: inputKeyboardType, ki: keybdInput{wVk: vkTab, dwFlags: keyEventfKeyUp}},
			winKeybdInput{inputType: inputKeyboardType, ki: keybdInput{wVk: vkLWin, dwFlags: keyEventfKeyUp}},
		)
	}

	vk, ok := mapKeyCode(keyCode)
	if !ok {
		return fmt.Errorf("input: unsupported keyCode %q", keyCode)
	}
	return sendKeybdInputs(
		winKeybdInput{inputType: inputKeyboardType, ki: keybdInput{wVk: vk}},
		winKeybdInput{inputType: inputKeyboardType, ki: keybdInput{wVk: vk, dwFlags: keyEventfKeyUp}},
	)
}

func mapKeyCode(keyCode string) (uint16, bool) {
	switch keyCode {
	case "BACK":
		return vkBrowserBack, true
	case "HOME":
		return vkLWin, true
	case "ENTER":
		return vkReturn, true
	case "ESC":
		return vkEscape, true
	case "VOLUME_UP":
		return vkVolumeUp, true
	case "VOLUME_DOWN":
		return vkVolumeDown, true
	case "DPAD_UP":
		return vkUp, true
	case "DPAD_DOWN":
		return vkDown, true
	case "DPAD_LEFT":
		return vkLeft, true
	case "DPAD_RIGHT":
		return vkRight, true
	default:
		return 0, false
	}
}

func (b *windowsBackend) sendUnicodeText(text string) error {
	if text == "" {
		return nil
	}
	units := utf16.Encode([]rune(text))
	inputs := make([]winKeybdInput, 0, len(units)*2)
	for _, u := range units {
		inputs = append(inputs,
			winKeybdInput{
				inputType: inputKeyboardType,
				ki: keybdInput{
					wScan:   u,
					dwFlags: keyEventfUnicode,
				},
			},
			winKeybdInput{
				inputType: inputKeyboardType,
				ki: keybdInput{
					wScan:   u,
					dwFlags: keyEventfUnicode | keyEventfKeyUp,
				},
			},
		)
	}
	return sendKeybdInputs(inputs...)
}
