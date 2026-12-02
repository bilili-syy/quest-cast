//go:build windows

package syswin

import (
	"errors"
	"fmt"
	"os"
	"syscall"
	"unsafe"
)

const (
	hkeyCurrentUser   uintptr = 0x80000001
	keyQueryValue     uintptr = 0x0001
	keySetValue       uintptr = 0x0002
	keyRead           uintptr = 0x20019
	keyWrite          uintptr = 0x20006
	regSZ             uintptr = 1
	regOptionNonVol   uintptr = 0
	errFileNotFound   uintptr = 2
	autoStartRunKey           = `Software\Microsoft\Windows\CurrentVersion\Run`
)

var (
	advapi32DLL         = syscall.NewLazyDLL("advapi32.dll")
	procRegCreateKeyExW = advapi32DLL.NewProc("RegCreateKeyExW")
	procRegSetValueExW  = advapi32DLL.NewProc("RegSetValueExW")
	procRegDeleteValueW = advapi32DLL.NewProc("RegDeleteValueW")
	procRegQueryValueEx = advapi32DLL.NewProc("RegQueryValueExW")
	procRegCloseKey     = advapi32DLL.NewProc("RegCloseKey")
)

// SetAutoStart writes or deletes HKCU\Software\Microsoft\Windows\CurrentVersion\Run\QuestLinkCast.
func SetAutoStart(enabled bool, exePath string) error {
	if enabled && exePath == "" {
		p, err := os.Executable()
		if err != nil {
			return fmt.Errorf("resolve executable path: %w", err)
		}
		exePath = p
	}

	subKeyPtr, err := syscall.UTF16PtrFromString(autoStartRunKey)
	if err != nil {
		return err
	}
	valNamePtr, err := syscall.UTF16PtrFromString(AutoStartValueName)
	if err != nil {
		return err
	}

	var hKey uintptr
	rc, _, _ := procRegCreateKeyExW.Call(
		hkeyCurrentUser,
		uintptr(unsafe.Pointer(subKeyPtr)),
		0,
		0,
		regOptionNonVol,
		keyRead|keyWrite|keySetValue|keyQueryValue,
		0,
		uintptr(unsafe.Pointer(&hKey)),
		0,
	)
	if rc != 0 {
		return fmt.Errorf("RegCreateKeyExW failed with code %d", rc)
	}
	defer procRegCloseKey.Call(hKey)

	if !enabled {
		rc, _, _ = procRegDeleteValueW.Call(hKey, uintptr(unsafe.Pointer(valNamePtr)))
		if rc != 0 && rc != errFileNotFound {
			return fmt.Errorf("RegDeleteValueW failed with code %d", rc)
		}
		return nil
	}

	cmd := FormatAutoStartCommand(exePath)
	if cmd == "" {
		return errors.New("empty autostart command")
	}
	utf16Val, err := syscall.UTF16FromString(cmd)
	if err != nil {
		return err
	}
	byteLen := uintptr(len(utf16Val) * 2)
	rc, _, _ = procRegSetValueExW.Call(
		hKey,
		uintptr(unsafe.Pointer(valNamePtr)),
		0,
		regSZ,
		uintptr(unsafe.Pointer(&utf16Val[0])),
		byteLen,
	)
	if rc != 0 {
		return fmt.Errorf("RegSetValueExW failed with code %d", rc)
	}
	return nil
}

// IsAutoStartEnabled reports whether HKCU\...\Run\QuestLinkCast is present and non-empty.
func IsAutoStartEnabled() (bool, error) {
	subKeyPtr, err := syscall.UTF16PtrFromString(autoStartRunKey)
	if err != nil {
		return false, err
	}
	valNamePtr, err := syscall.UTF16PtrFromString(AutoStartValueName)
	if err != nil {
		return false, err
	}

	var hKey uintptr
	rc, _, _ := procRegCreateKeyExW.Call(
		hkeyCurrentUser,
		uintptr(unsafe.Pointer(subKeyPtr)),
		0,
		0,
		regOptionNonVol,
		keyRead|keyQueryValue,
		0,
		uintptr(unsafe.Pointer(&hKey)),
		0,
	)
	if rc != 0 {
		return false, fmt.Errorf("RegCreateKeyExW failed with code %d", rc)
	}
	defer procRegCloseKey.Call(hKey)

	var valType uint32
	var dataSize uint32
	rc, _, _ = procRegQueryValueEx.Call(
		hKey,
		uintptr(unsafe.Pointer(valNamePtr)),
		0,
		uintptr(unsafe.Pointer(&valType)),
		0,
		uintptr(unsafe.Pointer(&dataSize)),
	)
	if rc == errFileNotFound {
		return false, nil
	}
	if rc != 0 {
		return false, fmt.Errorf("RegQueryValueExW failed with code %d", rc)
	}
	return dataSize > 2, nil
}
