package main

import (
	"context"
	"testing"
)

func TestRegistrationFailure(t *testing.T) {
	for _, tc := range []struct {
		err         error
		state, want string
	}{
		{context.Canceled, "NeedsMachineAuth", "login"},
		{nil, "NeedsLogin", "login"},
		{context.DeadlineExceeded, "NeedsMachineAuth", "approval_timeout"},
		{context.DeadlineExceeded, "NeedsLogin", "login_timeout"},
	} {
		if got := registrationFailure(tc.err, tc.state); got != tc.want {
			t.Errorf("%s: got %s, want %s", tc.state, got, tc.want)
		}
	}
}
