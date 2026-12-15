package main

import (
	"strings"
	"testing"
)

func TestDoctorDeviceChecks(t *testing.T) {
	cases := []struct {
		props      map[string]string
		androidOK  bool
		lines      string
		failedWant int
	}{
		{
			props:     map[string]string{"manufacturer": "Xiaomi", "release": "15", "sdk": "35", "adbinput": "1"},
			androidOK: true,
			lines:     "ok    android: Android 15 (API 35)\nok    input: persist.security.adbinput=1\n",
		},
		{
			props:      map[string]string{"manufacturer": "Xiaomi", "release": "13", "sdk": "33", "adbinput": ""},
			lines:      "fail  android: Android 13 (API 33); adbx needs Android 14 (API 34) or later\nfail  input: turn on \"USB debugging (Security settings)\" in Developer options, or taps fail with inject_denied (persist.security.adbinput=\"\")\n",
			failedWant: 2,
		},
		{
			props:     map[string]string{"manufacturer": "samsung", "release": "14", "sdk": "34", "adbinput": ""},
			androidOK: true,
			lines:     "ok    android: Android 14 (API 34)\nskip  input: no check without side effects for \"samsung\"; inject_denied on a tap means the system blocks input from adb\n",
		},
		{
			props:      map[string]string{"manufacturer": "Google", "release": "", "sdk": "", "adbinput": ""},
			lines:      "fail  android: cannot read the API level: ro.build.version.sdk is \"\"\nskip  input: no check without side effects for \"Google\"; inject_denied on a tap means the system blocks input from adb\n",
			failedWant: 1,
		},
	}
	for _, c := range cases {
		var out strings.Builder
		dr := &doctor{w: &out}
		if got := dr.android(c.props); got != c.androidOK {
			t.Errorf("android(%v) = %v, want %v", c.props, got, c.androidOK)
		}
		dr.input(c.props)
		if out.String() != c.lines {
			t.Errorf("props %v printed\n%s\nwant\n%s", c.props, out.String(), c.lines)
		}
		if dr.failed != c.failedWant {
			t.Errorf("props %v: failed = %d, want %d", c.props, dr.failed, c.failedWant)
		}
	}
}

func TestADBRelease(t *testing.T) {
	out := "Android Debug Bridge version 1.0.41\nVersion 36.0.0-13206524\nInstalled as /sdk/platform-tools/adb\n"
	if got := adbRelease(out); got != "Version 36.0.0-13206524" {
		t.Errorf("adbRelease = %q", got)
	}
	if got := adbRelease("Android Debug Bridge version 1.0.39\n"); got != "Android Debug Bridge version 1.0.39" {
		t.Errorf("adbRelease without a Version line = %q", got)
	}
}
