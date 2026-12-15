package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"strconv"
	"strings"
)

// device is the adb server address and device serial, resolved once per command.
type device struct {
	host   string
	port   string
	serial string
	// triedStart: this command already ran `adb start-server`; it is tried once.
	triedStart bool
}

// adbServerAddr follows adb's own precedence: ADB_SERVER_SOCKET, then
// ANDROID_ADB_SERVER_ADDRESS / ANDROID_ADB_SERVER_PORT, then 127.0.0.1:5037.
func adbServerAddr() (host, port string, err error) {
	if sock := os.Getenv("ADB_SERVER_SOCKET"); sock != "" {
		return parseServerSocket(sock)
	}
	host = os.Getenv("ANDROID_ADB_SERVER_ADDRESS")
	if host == "" {
		host = "127.0.0.1"
	}
	port = os.Getenv("ANDROID_ADB_SERVER_PORT")
	if port == "" {
		port = "5037"
	}
	return host, port, nil
}

// parseServerSocket reads tcp:PORT, tcp:HOST:PORT or tcp:[IPv6]:PORT, as adb does.
func parseServerSocket(sock string) (host, port string, err error) {
	bad := func(why string) error {
		return &cliError{code: "adb_unreachable", message: "unsupported ADB_SERVER_SOCKET " + strconv.Quote(sock) + ": " + why}
	}
	rest, ok := strings.CutPrefix(sock, "tcp:")
	if !ok {
		return "", "", bad("only tcp: is supported")
	}
	host, port = "127.0.0.1", rest
	if strings.Contains(rest, ":") {
		if host, port, err = net.SplitHostPort(rest); err != nil {
			return "", "", bad(err.Error())
		}
	}
	if n, err := strconv.Atoi(port); err != nil || n < 1 || n > 65535 {
		return "", "", bad("bad port " + strconv.Quote(port))
	}
	return host, port, nil
}

// resolveDevice picks the serial from -s, ANDROID_SERIAL, or the only device in "device" state.
func resolveDevice(ctx context.Context, serial string) (*device, error) {
	host, port, err := adbServerAddr()
	if err != nil {
		return nil, err
	}
	d := &device{host: host, port: port, serial: serial}
	if d.serial == "" {
		d.serial = os.Getenv("ANDROID_SERIAL")
	}
	if d.serial != "" {
		return d, nil
	}
	list, err := d.hostQuery(ctx, "host:devices")
	if err != nil {
		return nil, err
	}
	var ready, other []string
	for _, line := range strings.Split(strings.TrimSpace(list), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		if fields[1] == "device" {
			ready = append(ready, fields[0])
		} else {
			other = append(other, fields[0]+" ("+fields[1]+")")
		}
	}
	switch len(ready) {
	case 1:
		d.serial = ready[0]
		return d, nil
	case 0:
		msg := "no device connected"
		if len(other) > 0 {
			msg = "no usable device: " + strings.Join(other, ", ")
		}
		return nil, &cliError{code: "device_error", message: msg}
	default:
		return nil, &cliError{code: "device_error", message: "more than one device: " + strings.Join(ready, ", ") + "; use -s or ANDROID_SERIAL"}
	}
}

// dial connects to the adb server. A local server that does not answer is started once with
// `adb start-server`, as the adb command itself does; a remote one is only reported.
func (d *device) dial(ctx context.Context) (net.Conn, error) {
	conn, err := d.dialOnce(ctx)
	if err == nil || !isCode(err, "adb_unreachable") || d.triedStart {
		return conn, err
	}
	addr := net.JoinHostPort(d.host, d.port)
	if !isLocalHost(d.host) {
		return nil, &cliError{code: "adb_unreachable", message: err.(*cliError).message + " (adbx starts only a local adb server)"}
	}
	d.triedStart = true
	if err := startADBServer(ctx); err != nil {
		return nil, err
	}
	fmt.Fprintln(os.Stderr, "adbx: the adb server at "+addr+" was not running; started it with `adb start-server`")
	return d.dialOnce(ctx)
}

func (d *device) dialOnce(ctx context.Context) (net.Conn, error) {
	var dialer net.Dialer
	conn, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(d.host, d.port))
	if err != nil {
		if timedOut(ctx, err) {
			return nil, timeoutError(ctx)
		}
		return nil, &cliError{code: "adb_unreachable", message: fmt.Sprintf("cannot connect to adb server at %s: %v", net.JoinHostPort(d.host, d.port), err)}
	}
	if deadline, ok := ctx.Deadline(); ok {
		if err := conn.SetDeadline(deadline); err != nil {
			conn.Close()
			return nil, &cliError{code: "internal", message: "set connection deadline: " + err.Error()}
		}
	}
	return conn, nil
}

// adbFail is a FAIL reply from the adb server.
type adbFail struct{ msg string }

func (e *adbFail) Error() string { return e.msg }

// adbRequest sends one length-prefixed request and reads OKAY or FAIL.
func adbRequest(conn net.Conn, payload string) error {
	if _, err := fmt.Fprintf(conn, "%04x%s", len(payload), payload); err != nil {
		return err
	}
	status := make([]byte, 4)
	if _, err := io.ReadFull(conn, status); err != nil {
		return err
	}
	switch string(status) {
	case "OKAY":
		return nil
	case "FAIL":
		msg, err := readHexPrefixed(conn)
		if err != nil {
			return err
		}
		return &adbFail{msg: msg}
	default:
		return fmt.Errorf("unexpected adb reply %q", status)
	}
}

func readHexPrefixed(r io.Reader) (string, error) {
	head := make([]byte, 4)
	if _, err := io.ReadFull(r, head); err != nil {
		return "", err
	}
	n, err := strconv.ParseUint(string(head), 16, 16)
	if err != nil {
		return "", fmt.Errorf("bad adb length %q", head)
	}
	body := make([]byte, n)
	if _, err := io.ReadFull(r, body); err != nil {
		return "", err
	}
	return string(body), nil
}

// hostQuery runs a host service that answers with one length-prefixed payload.
func (d *device) hostQuery(ctx context.Context, service string) (string, error) {
	conn, err := d.dial(ctx)
	if err != nil {
		return "", err
	}
	defer conn.Close()
	if err := adbRequest(conn, service); err != nil {
		return "", wrapConnErr(ctx, "adb_error", err)
	}
	out, err := readHexPrefixed(conn)
	if err != nil {
		return "", wrapConnErr(ctx, "adb_error", err)
	}
	return out, nil
}

// openAbstract connects straight to a localabstract socket on the device through the adb server.
func (d *device) openAbstract(ctx context.Context, name string) (net.Conn, error) {
	conn, err := d.dial(ctx)
	if err != nil {
		return nil, err
	}
	if err := adbRequest(conn, "host:transport:"+d.serial); err != nil {
		conn.Close()
		return nil, wrapConnErr(ctx, "device_error", err)
	}
	if err := adbRequest(conn, "localabstract:"+name); err != nil {
		conn.Close()
		var fail *adbFail
		switch {
		case errors.As(err, &fail) && fail.msg == "closed":
			// adbd's answer when nothing listens on the socket (checked on a real device).
			return nil, &cliError{code: "server_not_running", message: "adbx server is not running on " + d.serial + "; run `adbx open`"}
		case errors.As(err, &fail) && strings.Contains(fail.msg, "device"):
			// The device went away after the transport was set up, e.g. "device offline".
			return nil, wrapConnErr(ctx, "device_error", err)
		}
		return nil, wrapConnErr(ctx, "adb_error", err)
	}
	return conn, nil
}

// wrapConnErr turns adb FAIL replies and I/O errors into a cliError with the given code.
func wrapConnErr(ctx context.Context, code string, err error) error {
	if timedOut(ctx, err) {
		return timeoutError(ctx)
	}
	var fail *adbFail
	if errors.As(err, &fail) {
		return &cliError{code: code, message: fail.msg}
	}
	return &cliError{code: code, message: err.Error()}
}

// timedOut covers both clocks: the context, and the connection deadline set from it, which can
// fire before the context's own timer has marked it done.
func timedOut(ctx context.Context, err error) bool {
	return ctx.Err() != nil || errors.Is(err, os.ErrDeadlineExceeded)
}

func isLocalHost(host string) bool {
	return host == "localhost" || net.ParseIP(host).IsLoopback()
}

// startADBServer runs `adb start-server` with no address flags: adb reads the same environment
// variables as adbServerAddr, and with -H it would not start a server at all.
func startADBServer(ctx context.Context) error {
	out, err := exec.CommandContext(ctx, "adb", "start-server").CombinedOutput()
	if ctx.Err() != nil {
		return timeoutError(ctx)
	}
	if err != nil {
		return &cliError{code: "adb_unreachable", message: fmt.Sprintf("the adb server was not running and `adb start-server` failed: %v: %s", err, strings.TrimSpace(string(out)))}
	}
	return nil
}

// adb runs the adb command against the resolved server and device.
func (d *device) adb(ctx context.Context, args ...string) (string, error) {
	full := append([]string{"-H", d.host, "-P", d.port, "-s", d.serial}, args...)
	cmd := exec.CommandContext(ctx, "adb", full...)
	var out bytes.Buffer
	cmd.Stdout = &out
	cmd.Stderr = &out
	err := cmd.Run()
	if ctx.Err() != nil {
		return "", timeoutError(ctx)
	}
	if err != nil {
		return "", &cliError{code: "adb_error", message: fmt.Sprintf("adb %s: %v: %s", strings.Join(args, " "), err, strings.TrimSpace(out.String()))}
	}
	return out.String(), nil
}
