package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"strconv"
	"strings"
)

// doctorIdle is the idle exit of a server doctor starts for its check, so it still goes away
// when stopping it fails.
const doctorIdle = 60

// minAPI mirrors the server's own check at start (api_level), so doctor can name the cause
// before anything is pushed.
const minAPI = 34

// doctor prints one line per check: ok, fail, or skip with the reason. A check whose
// prerequisite failed is skipped.
type doctor struct {
	w      io.Writer
	failed int
}

func cmdDoctor(ctx context.Context, serial string) error {
	dr := &doctor{w: os.Stdout}
	dr.run(ctx, serial)
	if dr.failed > 0 {
		return &cliError{code: "doctor_failed", message: fmt.Sprintf("%d check(s) failed", dr.failed)}
	}
	return nil
}

func (dr *doctor) line(status, name, detail string) {
	fmt.Fprintf(dr.w, "%-4s  %s: %s\n", status, name, detail)
}

func (dr *doctor) ok(name, detail string) { dr.line("ok", name, detail) }

func (dr *doctor) fail(name, detail string) {
	dr.failed++
	dr.line("fail", name, detail)
}

func (dr *doctor) skip(why string, names ...string) {
	for _, name := range names {
		dr.line("skip", name, why)
	}
}

func (dr *doctor) run(ctx context.Context, serial string) {
	if !dr.adbCommand(ctx) {
		dr.skip("needs adb", "adb server", "device", "android", "input", "uiautomation")
		return
	}
	host, port, err := adbServerAddr()
	if err != nil {
		dr.fail("adb server", err.Error())
		dr.skip("needs the adb server", "device", "android", "input", "uiautomation")
		return
	}
	server := &device{host: host, port: port}
	if _, err := server.hostQuery(ctx, "host:version"); err != nil {
		dr.fail("adb server", err.Error())
		dr.skip("needs the adb server", "device", "android", "input", "uiautomation")
		return
	}
	detail := net.JoinHostPort(host, port)
	if server.triedStart {
		detail += " (was not running; adbx started it)"
	}
	dr.ok("adb server", detail)

	d, err := resolveDevice(ctx, serial)
	if err != nil {
		dr.fail("device", err.Error())
		dr.skip("needs a device", "android", "input", "uiautomation")
		return
	}
	props, err := deviceProps(ctx, d)
	if err != nil {
		dr.fail("device", d.serial+": "+err.Error())
		dr.skip("needs a device", "android", "input", "uiautomation")
		return
	}
	dr.ok("device", fmt.Sprintf("%s (%s %s)", d.serial, props["manufacturer"], props["model"]))
	androidOK := dr.android(props)
	dr.input(props)
	if !androidOK {
		dr.skip("needs Android 14 or later", "uiautomation")
		return
	}
	dr.uiautomation(ctx, d)
}

// adbCommand checks that adb is on PATH and runs: open pushes the dex and starts the server
// with it.
func (dr *doctor) adbCommand(ctx context.Context) bool {
	path, err := exec.LookPath("adb")
	if err != nil {
		dr.fail("adb", "not found on PATH; install Android SDK Platform-Tools")
		return false
	}
	out, err := exec.CommandContext(ctx, path, "version").CombinedOutput()
	if err != nil {
		dr.fail("adb", fmt.Sprintf("%s version: %v: %s", path, err, strings.TrimSpace(string(out))))
		return false
	}
	dr.ok("adb", path+" ("+adbRelease(string(out))+")")
	return true
}

// adbRelease picks the platform-tools release ("Version 36.0.0-...") from `adb version`, or its
// first line when there is none.
func adbRelease(out string) string {
	lines := strings.Split(strings.TrimSpace(out), "\n")
	for _, l := range lines {
		if strings.HasPrefix(l, "Version ") {
			return strings.TrimSpace(l)
		}
	}
	return strings.TrimSpace(lines[0])
}

// deviceProps checks the device's state, since resolveDevice does not look up a serial from -s
// or ANDROID_SERIAL, then reads the system properties doctor needs in one adb shell call.
func deviceProps(ctx context.Context, d *device) (map[string]string, error) {
	state, err := d.hostQuery(ctx, "host-serial:"+d.serial+":get-state")
	if err != nil {
		return nil, err
	}
	if state != "device" {
		return nil, &cliError{code: "device_error", message: "state is " + state}
	}
	keys := [][2]string{
		{"manufacturer", "ro.product.manufacturer"},
		{"model", "ro.product.model"},
		{"release", "ro.build.version.release"},
		{"sdk", "ro.build.version.sdk"},
		{"adbinput", "persist.security.adbinput"},
	}
	var script []string
	for _, k := range keys {
		script = append(script, "echo "+k[0]+"=$(getprop "+k[1]+")")
	}
	out, err := d.adb(ctx, "shell", strings.Join(script, "; "))
	if err != nil {
		return nil, err
	}
	props := map[string]string{}
	for _, line := range strings.Split(out, "\n") {
		if name, value, ok := strings.Cut(strings.TrimRight(line, "\r"), "="); ok {
			props[name] = value
		}
	}
	for _, k := range keys {
		if _, ok := props[k[0]]; !ok {
			return nil, &cliError{code: "adb_error", message: "unexpected getprop output: " + strings.TrimSpace(out)}
		}
	}
	return props, nil
}

func (dr *doctor) android(props map[string]string) bool {
	api, err := strconv.Atoi(props["sdk"])
	if err != nil {
		dr.fail("android", "cannot read the API level: ro.build.version.sdk is "+strconv.Quote(props["sdk"]))
		return false
	}
	detail := fmt.Sprintf("Android %s (API %d)", props["release"], api)
	if api < minAPI {
		dr.fail("android", detail+"; adbx needs Android 14 (API 34) or later")
		return false
	}
	dr.ok("android", detail)
	return true
}

// input checks the one known block on input from adb: Xiaomi refuses injected events unless
// "USB debugging (Security settings)" is on. Other vendors have no check without a side effect.
func (dr *doctor) input(props map[string]string) {
	if !strings.EqualFold(props["manufacturer"], "Xiaomi") {
		dr.skip("no check without side effects for "+strconv.Quote(props["manufacturer"])+"; inject_denied on a tap means the system blocks input from adb", "input")
		return
	}
	if props["adbinput"] == "1" {
		dr.ok("input", "persist.security.adbinput=1")
		return
	}
	dr.fail("input", `turn on "USB debugging (Security settings)" in Developer options, or taps fail with inject_denied (persist.security.adbinput=`+strconv.Quote(props["adbinput"])+")")
}

// uiautomation checks that the server connects UiAutomation. A running server already shows it;
// otherwise doctor starts one and stops it again.
func (dr *doctor) uiautomation(ctx context.Context, d *device) {
	h, err := hello(ctx, d, nil)
	switch {
	case err == nil && h.SHA256 == serverSHA:
		dr.ok("uiautomation", fmt.Sprintf("connected by the running adbx server (pid %d)", h.PID))
		return
	case err == nil:
		dr.ok("uiautomation", fmt.Sprintf("connected by an adbx server of another version (pid %d); `adbx open` replaces it", h.PID))
		return
	case !isCode(err, "server_not_running"):
		dr.fail("uiautomation", err.Error())
		return
	}
	if _, err := launch(ctx, d, doctorIdle); err != nil {
		dr.fail("uiautomation", err.Error())
		return
	}
	if _, err := call(ctx, d, map[string]any{"cmd": "shutdown"}); err != nil {
		dr.fail("uiautomation", fmt.Sprintf("connected, but stopping the server again failed (%v); it exits after %ds idle", err, doctorIdle))
		return
	}
	dr.ok("uiautomation", "connected (doctor started the adbx server for this check, then stopped it)")
}
