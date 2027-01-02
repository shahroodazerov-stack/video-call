package main

import (
	"bufio"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

var kernel = syscall.NewLazyDLL("kernel32.dll")
var statusProc = kernel.NewProc("GetSystemPowerStatus")
var execProc = kernel.NewProc("SetThreadExecutionState")
var shellProc = syscall.NewLazyDLL("shell32.dll").NewProc("ShellExecuteW")
var messageProc = syscall.NewLazyDLL("user32.dll").NewProc("MessageBoxW")

func openDashboard() {
	verb, _ := syscall.UTF16PtrFromString("open")
	url, _ := syscall.UTF16PtrFromString(origin + "/")
	rc, _, _ := shellProc.Call(0, uintptr(unsafe.Pointer(verb)), uintptr(unsafe.Pointer(url)), 0, 0, 1)
	if rc <= 32 {
		showError("Open " + origin + " in your web browser to view the dashboard.")
	}
}
func showError(msg string) {
	body, _ := syscall.UTF16PtrFromString(msg)
	title, _ := syscall.UTF16PtrFromString("Payamresan Server")
	messageProc.Call(0, uintptr(unsafe.Pointer(body)), uintptr(unsafe.Pointer(title)), 0x30)
}
func status() (int, bool) {
	var info [12]byte
	ok, _, _ := statusProc.Call(uintptr(unsafe.Pointer(&info[0])))
	if ok == 0 || info[2] > 100 {
		return -1, info[0] == 1
	}
	return int(info[2]), info[0] == 1
}
func battery() int { n, _ := status(); return n }
func onAC() bool   { _, ac := status(); return ac }

func (s *server) power() {
	defer close(s.powerDone)
	// The system-awake request must be cleared by the same thread that set it.
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	const continuous = 0x80000000
	result, _, _ := execProc.Call(continuous | 1)
	awake := result != 0
	defer execProc.Call(continuous)
	s.setPower("starting", awake)
	script, _ := files.ReadFile("power.ps1")
	system := filepath.Join(os.Getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
	cmd := exec.Command(system, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", string(script))
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: 0x08000000}
	cmd.Env = append(os.Environ(), fmt.Sprintf("PAYAM_PARENT=%d", os.Getpid()))
	pipe, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		s.setPower("failed", awake)
		<-s.restore
		s.setPower("restored", false)
		return
	}
	channel := make(chan string, 10)
	go func() {
		defer close(channel)
		scan := bufio.NewScanner(pipe)
		for scan.Scan() {
			channel <- strings.TrimSpace(scan.Text())
		}
		_ = cmd.Wait()
	}()
	marker := filepath.Join(os.Getenv("LOCALAPPDATA"), "Payamresan", fmt.Sprintf("restore-%d", os.Getpid()))
	restore := s.restore
	var retry <-chan time.Time
	state := "starting"
	for {
		select {
		case line, ok := <-channel:
			if !ok {
				if state == "starting" || state == "active" || state == "partial" {
					state = "failed"
				}
				if state == "failed" && restore != nil {
					s.setPower("failed", awake)
					<-restore
					state = "restored"
				}
				s.setPower(state, false)
				return
			}
			switch line {
			case "active", "partial", "failed", "restore-error":
				state = line
			case "restored":
				if state != "failed" || restore == nil {
					state = line
				}
			}
			s.setPower(state, awake)
		case <-restore:
			restore = nil
			s.setPower("restoring", awake)
			retry = time.After(0)
		case <-retry:
			_ = os.WriteFile(marker, []byte("restore"), 0600)
			retry = time.After(time.Second)
		}
	}
}
