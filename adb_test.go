package main

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// fakeADB puts an adb script on PATH that logs its arguments and runs body.
func fakeADB(t *testing.T, body string) (logFile string) {
	t.Helper()
	dir := t.TempDir()
	logFile = filepath.Join(dir, "calls")
	script := "#!/bin/sh\necho \"$@\" >> '" + logFile + "'\n" + body + "\n"
	if err := os.WriteFile(filepath.Join(dir, "adb"), []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	return logFile
}

// closedPort returns a local port with nothing listening on it.
func closedPort(t *testing.T) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	_, port, _ := net.SplitHostPort(l.Addr().String())
	l.Close()
	return port
}

func calls(t *testing.T, logFile string) string {
	t.Helper()
	b, err := os.ReadFile(logFile)
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	return string(b)
}

func TestDialStartsLocalServerOnce(t *testing.T) {
	logFile := fakeADB(t, "exit 0")
	d := &device{host: "127.0.0.1", port: closedPort(t)}
	ctx := context.Background()
	// The fake starts nothing, so both dials still fail, but only the first runs adb.
	if _, err := d.dial(ctx); !isCode(err, "adb_unreachable") {
		t.Fatalf("first dial: %v, want adb_unreachable", err)
	}
	if _, err := d.dial(ctx); !isCode(err, "adb_unreachable") {
		t.Fatalf("second dial: %v, want adb_unreachable", err)
	}
	if got := calls(t, logFile); got != "start-server\n" {
		t.Errorf("adb calls = %q, want one start-server", got)
	}
}

func TestDialReportsFailedStart(t *testing.T) {
	fakeADB(t, "echo 'cannot bind' >&2; exit 1")
	d := &device{host: "localhost", port: closedPort(t)}
	_, err := d.dial(context.Background())
	if !isCode(err, "adb_unreachable") || !strings.Contains(err.Error(), "`adb start-server` failed") || !strings.Contains(err.Error(), "cannot bind") {
		t.Errorf("dial = %v, want adb_unreachable with the start-server output", err)
	}
}

func TestDialDoesNotStartRemoteServer(t *testing.T) {
	logFile := fakeADB(t, "exit 0")
	// adb itself starts a server only for a local address, so adbx does the same.
	d := &device{host: "adb-host.invalid", port: "5037"}
	_, err := d.dial(context.Background())
	if !isCode(err, "adb_unreachable") || !strings.Contains(err.Error(), "only a local adb server") {
		t.Errorf("dial = %v, want adb_unreachable for a remote server", err)
	}
	if got := calls(t, logFile); got != "" {
		t.Errorf("adb calls = %q, want none", got)
	}
}

func TestIsLocalHost(t *testing.T) {
	for host, want := range map[string]bool{
		"127.0.0.1": true, "localhost": true, "::1": true, "127.0.0.2": true,
		"192.168.1.5": false, "adb-host": false, "": false,
	} {
		if got := isLocalHost(host); got != want {
			t.Errorf("isLocalHost(%q) = %v, want %v", host, got, want)
		}
	}
}
