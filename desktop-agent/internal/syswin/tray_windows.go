//go:build windows

package syswin

import (
	"fmt"
	"runtime"
	"sync"
	"syscall"
	"unsafe"
)

const (
	wmApp           = 0x8000
	wmTrayCallback  = wmApp + 1
	wmDestroy       = 0x0002
	wmClose         = 0x0010
	wmCommand       = 0x0111
	wmLButtonDblClk = 0x0203
	wmRButtonUp     = 0x0205
	wmContextMenu   = 0x007B

	nimAdd    = 0x00000000
	nimModify = 0x00000001
	nimDelete = 0x00000002

	nifMessage = 0x00000001
	nifIcon    = 0x00000002
	nifTip     = 0x00000004
	nifInfo    = 0x00000010

	niifInfo            = 0x00000001
	ninBalloonUserClick = 0x0405

	mfString      = 0x00000000
	mfSeparator   = 0x00000800
	tpmBottomAlign = 0x0020
	tpmLeftAlign   = 0x0000
	tpmRightButton = 0x0002

	idiApplication = 32512

	menuOpenConsole = 1001
	menuQuitApp     = 1002
)

var (
	shell32DLL          = syscall.NewLazyDLL("shell32.dll")
	user32DLL           = syscall.NewLazyDLL("user32.dll")
	procShellNotifyIcon = shell32DLL.NewProc("Shell_NotifyIconW")
	procGetModuleHandle = kernel32DLL.NewProc("GetModuleHandleW")
	procRegisterClassEx = user32DLL.NewProc("RegisterClassExW")
	procCreateWindowEx  = user32DLL.NewProc("CreateWindowExW")
	procDefWindowProc   = user32DLL.NewProc("DefWindowProcW")
	procGetMessage      = user32DLL.NewProc("GetMessageW")
	procTranslateMsg    = user32DLL.NewProc("TranslateMessage")
	procDispatchMsg     = user32DLL.NewProc("DispatchMessageW")
	procPostMessage     = user32DLL.NewProc("PostMessageW")
	procPostQuitMessage = user32DLL.NewProc("PostQuitMessage")
	procDestroyWindow   = user32DLL.NewProc("DestroyWindow")
	procCreatePopupMenu = user32DLL.NewProc("CreatePopupMenu")
	procAppendMenu      = user32DLL.NewProc("AppendMenuW")
	procTrackPopupMenu  = user32DLL.NewProc("TrackPopupMenu")
	procDestroyMenu     = user32DLL.NewProc("DestroyMenu")
	procSetForeground   = user32DLL.NewProc("SetForegroundWindow")
	procGetCursorPos    = user32DLL.NewProc("GetCursorPos")
	procLoadIcon        = user32DLL.NewProc("LoadIconW")
)

type wndClassExW struct {
	cbSize        uint32
	style         uint32
	lpfnWndProc   uintptr
	cbClsExtra    int32
	cbWndExtra    int32
	hInstance     uintptr
	hIcon         uintptr
	hCursor       uintptr
	hbrBackground uintptr
	lpszMenuName  *uint16
	lpszClassName *uint16
	hIconSm       uintptr
}

type point struct {
	x int32
	y int32
}

type msg struct {
	hWnd     uintptr
	message  uint32
	wParam   uintptr
	lParam   uintptr
	time     uint32
	pt       point
	lPrivate uint32
}

type notifyIconDataW struct {
	cbSize           uint32
	hWnd             uintptr
	uID              uint32
	uFlags           uint32
	uCallbackMessage uint32
	hIcon            uintptr
	szTip            [128]uint16
	dwState          uint32
	dwStateMask      uint32
	szInfo           [256]uint16
	uVersion         uint32
	szInfoTitle      [64]uint16
	dwInfoFlags      uint32
	guidItem         [16]byte
	hBalloonIcon     uintptr
}

var (
	trayRegistryMu sync.RWMutex
	trayByHwnd     = make(map[uintptr]*Tray)
	wndProcOnce    sync.Once
	wndProcPtr     uintptr
)

// Tray manages a pure Win32 notification area icon and right-click context menu.
type Tray struct {
	mu       sync.Mutex
	hwnd     uintptr
	nid      notifyIconDataW
	onOpen   func()
	onQuit   func()
	done     chan struct{}
	stopOnce sync.Once
	active   bool
}

// StartTray launches the Windows system tray icon on a dedicated OS-locked thread.
func StartTray(tooltip string, onOpen, onQuit func()) (*Tray, error) {
	if tooltip == "" {
		tooltip = "星链投屏"
	}
	t := &Tray{
		onOpen: onOpen,
		onQuit: onQuit,
		done:   make(chan struct{}),
	}

	readyCh := make(chan error, 1)
	go t.runLoop(tooltip, readyCh)

	if err := <-readyCh; err != nil {
		return nil, err
	}
	return t, nil
}

// Active reports whether the tray icon is currently running.
func (t *Tray) Active() bool {
	if t == nil {
		return false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.active
}

// Notify displays a Windows system tray balloon toast notification.
// Clicking the balloon invokes the tray's onOpen callback.
func (t *Tray) Notify(title, message string) {
	if t == nil {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if !t.active || t.hwnd == 0 {
		return
	}
	nid := t.nid
	nid.cbSize = uint32(unsafe.Sizeof(notifyIconDataW{}))
	nid.uFlags = nifInfo
	nid.dwInfoFlags = niifInfo
	nid.szInfoTitle = [64]uint16{}
	nid.szInfo = [256]uint16{}

	if u16Title, err := syscall.UTF16FromString(title); err == nil {
		maxLen := len(nid.szInfoTitle) - 1
		if len(u16Title) > maxLen {
			u16Title = u16Title[:maxLen]
		}
		copy(nid.szInfoTitle[:], u16Title)
	}
	if u16Msg, err := syscall.UTF16FromString(message); err == nil {
		maxLen := len(nid.szInfo) - 1
		if len(u16Msg) > maxLen {
			u16Msg = u16Msg[:maxLen]
		}
		copy(nid.szInfo[:], u16Msg)
	}
	_, _, _ = procShellNotifyIcon.Call(nimModify, uintptr(unsafe.Pointer(&nid)))
}

// Stop removes the tray icon and exits the hidden window message loop cleanly.
func (t *Tray) Stop() {
	if t == nil {
		return
	}
	t.stopOnce.Do(func() {
		t.mu.Lock()
		hwnd := t.hwnd
		t.mu.Unlock()
		if hwnd != 0 {
			_, _, _ = procPostMessage.Call(hwnd, wmClose, 0, 0)
		}
		<-t.done
	})
}

func (t *Tray) runLoop(tooltip string, readyCh chan<- error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	defer close(t.done)

	hInst, _, _ := procGetModuleHandle.Call(0)
	className, err := syscall.UTF16PtrFromString("QuestLinkCastTrayWindowClass")
	if err != nil {
		readyCh <- err
		return
	}
	windowTitle, err := syscall.UTF16PtrFromString("QuestLinkCastTray")
	if err != nil {
		readyCh <- err
		return
	}

	wndProcOnce.Do(func() {
		wndProcPtr = syscall.NewCallback(trayWndProc)
	})

	wc := wndClassExW{
		cbSize:        uint32(unsafe.Sizeof(wndClassExW{})),
		lpfnWndProc:   wndProcPtr,
		hInstance:     hInst,
		lpszClassName: className,
	}
	// RegisterClassExW may return 0 if class is already registered; ignore error and attempt CreateWindowExW.
	_, _, _ = procRegisterClassEx.Call(uintptr(unsafe.Pointer(&wc)))

	hwnd, _, createErr := procCreateWindowEx.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(windowTitle)),
		0,
		0, 0, 0, 0,
		0, 0, hInst, 0,
	)
	if hwnd == 0 {
		readyCh <- fmt.Errorf("CreateWindowExW failed: %w", createErr)
		return
	}

	icon, _, _ := procLoadIcon.Call(0, idiApplication)
	nid := notifyIconDataW{
		cbSize:           uint32(unsafe.Sizeof(notifyIconDataW{})),
		hWnd:             hwnd,
		uID:              1,
		uFlags:           nifMessage | nifIcon | nifTip,
		uCallbackMessage: wmTrayCallback,
		hIcon:            icon,
	}
	if tipUTF16, err := syscall.UTF16FromString(tooltip); err == nil {
		copy(nid.szTip[:len(nid.szTip)-1], tipUTF16)
	}

	t.mu.Lock()
	t.hwnd = hwnd
	t.nid = nid
	t.active = true
	t.mu.Unlock()

	trayRegistryMu.Lock()
	trayByHwnd[hwnd] = t
	trayRegistryMu.Unlock()

	ok, _, addErr := procShellNotifyIcon.Call(nimAdd, uintptr(unsafe.Pointer(&nid)))
	if ok == 0 {
		trayRegistryMu.Lock()
		delete(trayByHwnd, hwnd)
		trayRegistryMu.Unlock()
		_, _, _ = procDestroyWindow.Call(hwnd)
		t.mu.Lock()
		t.active = false
		t.hwnd = 0
		t.mu.Unlock()
		readyCh <- fmt.Errorf("Shell_NotifyIconW(NIM_ADD) failed: %w", addErr)
		return
	}

	readyCh <- nil

	var m msg
	for {
		ret, _, _ := procGetMessage.Call(uintptr(unsafe.Pointer(&m)), 0, 0, 0)
		if int32(ret) <= 0 {
			break
		}
		_, _, _ = procTranslateMsg.Call(uintptr(unsafe.Pointer(&m)))
		_, _, _ = procDispatchMsg.Call(uintptr(unsafe.Pointer(&m)))
	}

	_, _, _ = procShellNotifyIcon.Call(nimDelete, uintptr(unsafe.Pointer(&nid)))
	trayRegistryMu.Lock()
	delete(trayByHwnd, hwnd)
	trayRegistryMu.Unlock()

	t.mu.Lock()
	t.active = false
	t.hwnd = 0
	t.mu.Unlock()
}

func trayWndProc(hwnd uintptr, message uint32, wParam, lParam uintptr) uintptr {
	trayRegistryMu.RLock()
	t := trayByHwnd[hwnd]
	trayRegistryMu.RUnlock()

	switch message {
	case wmTrayCallback:
		ev := uint32(lParam & 0xFFFF)
		switch ev {
		case wmLButtonDblClk, ninBalloonUserClick:
			if t != nil && t.onOpen != nil {
				go t.onOpen()
			}
			return 0
		case wmRButtonUp, wmContextMenu:
			showTrayMenu(hwnd)
			return 0
		}
	case wmCommand:
		cmdID := uint32(wParam & 0xFFFF)
		switch cmdID {
		case menuOpenConsole:
			if t != nil && t.onOpen != nil {
				go t.onOpen()
			}
			return 0
		case menuQuitApp:
			if t != nil && t.onQuit != nil {
				go t.onQuit()
			}
			return 0
		}
	case wmClose:
		_, _, _ = procDestroyWindow.Call(hwnd)
		return 0
	case wmDestroy:
		_, _, _ = procPostQuitMessage.Call(0)
		return 0
	}

	r, _, _ := procDefWindowProc.Call(hwnd, uintptr(message), wParam, lParam)
	return r
}

func showTrayMenu(hwnd uintptr) {
	hMenu, _, _ := procCreatePopupMenu.Call()
	if hMenu == 0 {
		return
	}
	defer procDestroyMenu.Call(hMenu)

	openLabel, _ := syscall.UTF16PtrFromString("打开控制台")
	quitLabel, _ := syscall.UTF16PtrFromString("退出星链投屏")

	_, _, _ = procAppendMenu.Call(hMenu, mfString, menuOpenConsole, uintptr(unsafe.Pointer(openLabel)))
	_, _, _ = procAppendMenu.Call(hMenu, mfSeparator, 0, 0)
	_, _, _ = procAppendMenu.Call(hMenu, mfString, menuQuitApp, uintptr(unsafe.Pointer(quitLabel)))

	var pt point
	_, _, _ = procGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
	_, _, _ = procSetForeground.Call(hwnd)
	_, _, _ = procTrackPopupMenu.Call(
		hMenu,
		tpmBottomAlign|tpmLeftAlign|tpmRightButton,
		uintptr(pt.x),
		uintptr(pt.y),
		0,
		hwnd,
		0,
	)
}
