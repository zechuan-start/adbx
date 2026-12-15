package main

import (
	"context"
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"
)

//go:embed build/adbx-server.dex
var serverDex []byte

var serverSHA = func() string {
	sum := sha256.Sum256(serverDex)
	return hex.EncodeToString(sum[:])
}()

const (
	remoteDex     = "/data/local/tmp/adbx-server.dex"
	remoteDexTmp  = remoteDex + ".tmp"
	mainClass     = "adbx.Main"
	processName   = "adbx"
	helloTimeout  = 10 * time.Second
	helloInterval = 100 * time.Millisecond
	aliveInterval = 300 * time.Millisecond
	// cleanupTimeout bounds removing a partial upload; it does not borrow the command's deadline,
	// which may be what ran out.
	cleanupTimeout = 5 * time.Second
)

func hello(ctx context.Context, d *device, idle *int) (*response, error) {
	req := map[string]any{"cmd": "hello"}
	if idle != nil {
		req["idle_exit"] = *idle
	}
	return call(ctx, d, req)
}

func isCode(err error, code string) bool {
	var ce *cliError
	return errors.As(err, &ce) && ce.code == code
}

func cmdOpen(ctx context.Context, d *device, idle int) error {
	h, err := hello(ctx, d, &idle)
	switch {
	case err == nil && h.SHA256 == serverSHA:
		fmt.Printf("server already running (pid %d, idle %s)\n", h.PID, formatIdle(h.IdleExit))
		return nil
	case err == nil:
		// An older build is running: stop it before replacing the dex.
		if _, err := call(ctx, d, map[string]any{"cmd": "shutdown"}); err != nil {
			return err
		}
	case !isCode(err, "server_not_running"):
		return err
	}
	h, err = launch(ctx, d, idle)
	if err != nil {
		return err
	}
	fmt.Printf("server started (pid %d, idle %s)\n", h.PID, formatIdle(h.IdleExit))
	return nil
}

// launch deploys the dex, starts a server and waits until it answers hello.
func launch(ctx context.Context, d *device, idle int) (*response, error) {
	if err := deploy(ctx, d); err != nil {
		return nil, err
	}
	started, err := start(ctx, d, idle)
	if err != nil {
		return nil, err
	}
	h, err := waitHello(ctx, d, idle, started.pid)
	var sf *startFailed
	if errors.As(err, &sf) {
		return nil, &cliError{code: "server_start_failed", message: sf.msg + startLogs(ctx, d, started.since)}
	}
	return h, err
}

// deploy pushes the embedded dex unless the device already has the same bytes.
func deploy(ctx context.Context, d *device) error {
	current, err := remoteSHA(ctx, d)
	if err != nil {
		return err
	}
	if current == serverSHA {
		return nil
	}
	tmp, err := os.CreateTemp("", "adbx-server-*.dex")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(serverDex); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if _, err := d.adb(ctx, "push", tmp.Name(), remoteDexTmp); err != nil {
		d.removeUpload()
		return err
	}
	if _, err := d.adb(ctx, "shell", "mv -f "+remoteDexTmp+" "+remoteDex); err != nil {
		d.removeUpload()
		return err
	}
	pushed, err := remoteSHA(ctx, d)
	if err != nil {
		return err
	}
	if pushed != serverSHA {
		return &cliError{code: "adb_error", message: "dex on device has sha256 " + pushed + " after push, want " + serverSHA}
	}
	return nil
}

// removeUpload deletes adbx's own partial upload after a failed deploy. A failure here is
// reported on stderr next to the deploy error, which stays the command's result.
func (d *device) removeUpload() {
	ctx, cancel := context.WithTimeout(context.Background(), cleanupTimeout)
	defer cancel()
	if _, err := d.adb(ctx, "shell", "rm -f "+remoteDexTmp); err != nil {
		fmt.Fprintf(os.Stderr, "warning: could not remove %s from the device: %v\n", remoteDexTmp, err)
	}
}

// remoteSHA returns the sha256 of the dex on the device, or "" when it is absent.
func remoteSHA(ctx context.Context, d *device) (string, error) {
	out, err := d.adb(ctx, "shell", "if [ -f "+remoteDex+" ]; then sha256sum "+remoteDex+"; fi")
	if err != nil {
		return "", err
	}
	fields := strings.Fields(out)
	if len(fields) == 0 {
		return "", nil
	}
	return fields[0], nil
}

type started struct {
	since string // device clock in epoch seconds, for logcat -T
	pid   string
}

// start launches the server detached from the adb shell.
func start(ctx context.Context, d *device, idle int) (*started, error) {
	script := fmt.Sprintf("date +%%s; CLASSPATH=%s nohup app_process / --nice-name=%s %s %s %d </dev/null >/dev/null 2>&1 & echo $!",
		remoteDex, processName, mainClass, serverSHA, idle)
	out, err := d.adb(ctx, "shell", script)
	if err != nil {
		return nil, err
	}
	fields := strings.Fields(out)
	if len(fields) != 2 {
		return nil, &cliError{code: "adb_error", message: "unexpected output from start script: " + strings.TrimSpace(out)}
	}
	return &started{since: fields[0], pid: fields[1]}, nil
}

// startFailed means the new server did not come up; cmdOpen adds its logs.
type startFailed struct{ msg string }

func (e *startFailed) Error() string { return e.msg }

// waitHello polls until the new server answers, failing early once its process is gone. The
// wait has its own 10 s limit inside the command's 30 s: running out of the first is a start
// failure, of the second a timeout.
func waitHello(ctx context.Context, d *device, idle int, pid string) (*response, error) {
	wctx, cancel := context.WithTimeout(ctx, helloTimeout)
	defer cancel()
	lastAliveCheck := time.Now()
	for {
		h, err := hello(wctx, d, &idle)
		if err == nil {
			if h.SHA256 != serverSHA {
				return nil, &startFailed{msg: fmt.Sprintf("a server with sha256 %s answered instead of the new one", h.SHA256)}
			}
			return h, nil
		}
		if err := waitErr(ctx, wctx, err); err != nil {
			return nil, err
		}
		if time.Since(lastAliveCheck) >= aliveInterval {
			lastAliveCheck = time.Now()
			alive, err := processAlive(wctx, d, pid)
			if err != nil {
				if err := waitErr(ctx, wctx, err); err != nil {
					return nil, err
				}
			} else if !alive {
				return nil, &startFailed{msg: fmt.Sprintf("server process %s exited before answering", pid)}
			}
		}
		select {
		case <-wctx.Done():
			return nil, waitErr(ctx, wctx, wctx.Err())
		case <-time.After(helloInterval):
		}
	}
}

// waitErr decides whether waitHello stops: nil keeps polling (server not listening yet). adb and
// device failures keep their own code; anything the new server answered is a start failure.
func waitErr(ctx, wctx context.Context, err error) error {
	switch {
	case ctx.Err() != nil:
		return timeoutError(ctx)
	case wctx.Err() != nil:
		return &startFailed{msg: fmt.Sprintf("no hello within %s", helloTimeout)}
	case isCode(err, "server_not_running"):
		return nil
	case isCode(err, "adb_unreachable"), isCode(err, "device_error"), isCode(err, "adb_error"):
		return err
	}
	return &startFailed{msg: err.Error()}
}

// processAlive asks the device whether pid still exists. An adb failure is an error, not a
// dead process.
func processAlive(ctx context.Context, d *device, pid string) (bool, error) {
	out, err := d.adb(ctx, "shell", "if kill -0 "+pid+" 2>/dev/null; then echo alive; else echo gone; fi")
	if err != nil {
		return false, err
	}
	switch strings.TrimSpace(out) {
	case "alive":
		return true, nil
	case "gone":
		return false, nil
	}
	return false, &cliError{code: "adb_error", message: "unexpected output from process check: " + strings.TrimSpace(out)}
}

// startLogs returns the adbx and AndroidRuntime log lines since the server was started. The tag
// adbx also carries runtime messages, because the process is named adbx.
func startLogs(ctx context.Context, d *device, since string) string {
	if since == "" {
		return ""
	}
	out, err := d.adb(ctx, "logcat", "-d", "-T", since+".000", "-s", "adbx", "AndroidRuntime")
	if err != nil {
		return "\n(could not read logcat: " + err.Error() + ")"
	}
	return "\nlogcat since start:\n" + strings.TrimRight(out, "\n")
}

func cmdClose(ctx context.Context, d *device) error {
	_, err := call(ctx, d, map[string]any{"cmd": "shutdown"})
	if isCode(err, "server_not_running") {
		fmt.Println("server not running")
		return nil
	}
	if err != nil {
		return err
	}
	fmt.Println("server stopped")
	return nil
}

func formatIdle(seconds int) string {
	if seconds == 0 {
		return "off"
	}
	return (time.Duration(seconds) * time.Second).String()
}
