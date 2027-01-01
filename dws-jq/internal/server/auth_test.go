package server

import (
	"bufio"
	"bytes"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/dws/dws-jq/internal/expr"
	"github.com/dws/dws-jq/internal/logging"
)

const testAppToken = "right-app-token"

// guardedServer is a Server that requires testAppToken; it is not ready yet.
func guardedServer(ev Evaluator) (*Server, *bytes.Buffer) {
	var buf bytes.Buffer
	log := logging.New(&buf, "json", nil)
	return New(ev, Options{Site: testSite, Timeout: testTimeout, AppToken: testAppToken}, log), &buf
}

func withToken(token string) http.Header {
	return http.Header{"Dapr-Api-Token": {token}}
}

// unreadableBody fails the test's intent if anything reads it.
type unreadableBody struct{ read bool }

func (b *unreadableBody) Read([]byte) (int, error) {
	b.read = true
	return 0, errors.New("body must not be read")
}

func TestRun_refusesCallsWithoutTheAppToken(t *testing.T) {
	tests := []struct {
		name     string
		header   http.Header
		supplied string
	}{
		{name: "no header"},
		{name: "empty", header: withToken("")},
		{name: "wrong", header: withToken("wrong-app-token"), supplied: "wrong-app-token"},
		{name: "prefix", header: withToken("right-app"), supplied: "right-app"},
		{name: "longer", header: withToken(testAppToken + "x"), supplied: testAppToken + "x"},
		{name: "other case", header: withToken("RIGHT-APP-TOKEN"), supplied: "RIGHT-APP-TOKEN"},
		{name: "as a bearer token", header: http.Header{"Authorization": {"Bearer " + testAppToken}}},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			ev := &countingEvaluator{}
			srv, buf := guardedServer(ev)
			srv.MarkReady(nil, nil)

			rec := do(srv, http.MethodPost, "/run", `{}`, tt.header)

			if rec.Code != http.StatusUnauthorized {
				t.Errorf("status = %d, want 401", rec.Code)
			}
			if got, want := strings.TrimSpace(rec.Body.String()), `{"error":"unauthorized"}`; got != want {
				t.Errorf("body = %s, want %s", got, want)
			}
			if n := ev.calls.Load(); n != 0 {
				t.Errorf("evaluated %d times, want 0", n)
			}
			records := logRecords(t, buf)
			if len(records) != 1 || records[0]["severity"] != "WARN" || records[0]["site"] != testSite {
				t.Errorf("log records = %v, want one WARN with the site", records)
			}
			if strings.Contains(buf.String(), testAppToken) ||
				(tt.supplied != "" && strings.Contains(buf.String(), tt.supplied)) {
				t.Error("the log contains a token")
			}
		})
	}
}

func TestRun_acceptsTheAppToken(t *testing.T) {
	ev := &countingEvaluator{result: expr.Result{Value: true, Truthy: true}}
	srv, _ := guardedServer(ev)
	srv.MarkReady(nil, nil)

	rec := do(srv, http.MethodPost, "/run", `{}`, withToken(testAppToken))

	if rec.Code != http.StatusOK || ev.calls.Load() != 1 {
		t.Errorf("status = %d after %d evaluations, want 200 after 1; body %s", rec.Code, ev.calls.Load(), rec.Body)
	}
}

// TestRun_checksTheTokenFirst: neither readiness nor the body matters to a
// client that is not the sidecar.
func TestRun_checksTheTokenFirst(t *testing.T) {
	srv, _ := guardedServer(&countingEvaluator{})
	body := &unreadableBody{}
	rec := httptest.NewRecorder()

	srv.Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/run", body))

	if rec.Code != http.StatusUnauthorized {
		t.Errorf("before MarkReady: status = %d, want 401", rec.Code)
	}
	if body.read {
		t.Error("the body of a refused request was read")
	}
	if rec := do(srv, http.MethodPost, "/run", `{}`, withToken(testAppToken)); rec.Code != http.StatusServiceUnavailable {
		t.Errorf("with the token before MarkReady: status = %d, want 503", rec.Code)
	}
}

// TestRun_refusesWithoutWaitingForTheBody needs a real connection: net/http
// reads the rest of a small body before it sends a response, which would let a
// client without the token hold the connection open.
func TestRun_refusesWithoutWaitingForTheBody(t *testing.T) {
	srv, _ := guardedServer(&countingEvaluator{})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()
	conn, err := net.Dial("tcp", ts.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}

	// One byte of the announced 32, and no more.
	if _, err := io.WriteString(conn, "POST /run HTTP/1.1\r\nHost: f\r\nContent-Length: 32\r\n\r\n{"); err != nil {
		t.Fatal(err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatalf("no response while the body is incomplete: %v", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusUnauthorized || !resp.Close {
		t.Errorf("status = %d, close = %t, want 401 and a closed connection", resp.StatusCode, resp.Close)
	}
}

func TestHealthz_needsNoToken(t *testing.T) {
	srv, _ := guardedServer(&countingEvaluator{})
	if rec := do(srv, http.MethodGet, "/healthz", "", nil); rec.Code != http.StatusServiceUnavailable {
		t.Errorf("before MarkReady: status = %d, want 503", rec.Code)
	}

	srv.MarkReady(nil, nil)

	if rec := do(srv, http.MethodGet, "/healthz", "", nil); rec.Code != http.StatusOK {
		t.Errorf("after MarkReady: status = %d, want 200", rec.Code)
	}
}
