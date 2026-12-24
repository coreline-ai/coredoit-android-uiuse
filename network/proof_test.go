package main

import (
	"bufio"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
)

func TestHosts(t *testing.T) {
	if !validHost.MatchString("coredoit-use.sample.ts.net") || validHost.MatchString("coredoit.ts.net.invalid") || validHost.MatchString("coredoit.ts.net/") {
		t.Fatal("invalid endpoint validation")
	}
}

func TestReadKey(t *testing.T) {
	value := strings.Repeat("A", 43)
	for _, invalid := range []string{value, value + "B\n", value[:42] + "\n", strings.Repeat("!", 43) + "\n"} {
		if _, err := readKey(strings.NewReader(invalid)); err == nil {
			t.Fatal("bad key accepted")
		}
	}
	if key, err := readKey(strings.NewReader(value + "\n")); err != nil || len(key) != 32 {
		t.Fatal("key rejected")
	}
}

func TestProofOnSameConnection(t *testing.T) {
	key := []byte(strings.Repeat("k", 32))
	for _, mode := range []string{"success", "forged", "extra", "closed", "error"} {
		t.Run(mode, func(t *testing.T) {
			client, peer := net.Pipe()
			defer peer.Close()
			defer client.Close()
			done := make(chan error, 1)
			go func() { done <- verify(client, key) }()
			r := bufio.NewReader(peer)
			req, err := http.ReadRequest(r)
			if err != nil || req.Host != loopback || req.Method != "GET" || req.Header.Get("Authorization") != "" || !strings.HasPrefix(req.URL.Path, "/internal/proof/") {
				t.Fatal("invalid challenge")
			}
			nonce := strings.TrimPrefix(req.URL.Path, "/internal/proof/")
			if b, err := base64.RawURLEncoding.DecodeString(nonce); err != nil || len(b) != 32 {
				t.Fatal("invalid nonce")
			}
			mac := hmac.New(sha256.New, key)
			mac.Write([]byte(nonce))
			body := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
			httpStatus := "200 OK"
			connection := "keep-alive"
			switch mode {
			case "forged":
				body = strings.Repeat("B", 43)
			case "extra":
				body += "!"
			case "closed":
				connection = "close"
			case "error":
				httpStatus = "403 Forbidden"
			}
			fmt.Fprintf(peer, "HTTP/1.1 %s\r\nConnection: %s\r\nContent-Length: %d\r\n\r\n%s", httpStatus, connection, len(body), body)
			if err := <-done; (err == nil) != (mode == "success") {
				t.Fatal("proof result mismatch")
			}
			if mode == "success" {
				go io.WriteString(client, "POST /mcp HTTP/1.1\r\n")
				if line, err := r.ReadString('\n'); err != nil || line != "POST /mcp HTTP/1.1\r\n" {
					t.Fatal("verified connection unavailable")
				}
			}
		})
	}
}
