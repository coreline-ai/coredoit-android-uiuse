package main

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"time"
)

const loopback = "127.0.0.1:8787"

var failedProof = errors.New("bridge verification failed")

func readKey(r io.Reader) ([]byte, error) {
	var line [44]byte
	if _, err := io.ReadFull(r, line[:]); err != nil || line[43] != '\n' {
		return nil, failedProof
	}
	key, err := base64.RawURLEncoding.Strict().DecodeString(string(line[:43]))
	if err != nil || len(key) != 32 {
		return nil, failedProof
	}
	return key, nil
}

// Request a fresh challenge response before allowing net/http to write any MCP
// headers. Any reconnect must repeat this check, including pooled transport retries.
func verifiedDial(key []byte) func(context.Context, string, string) (net.Conn, error) {
	return func(ctx context.Context, network, address string) (net.Conn, error) {
		if address != loopback || network != "tcp" || len(key) != 32 {
			return nil, failedProof
		}
		d := net.Dialer{Timeout: 3 * time.Second}
		conn, err := d.DialContext(ctx, network, address)
		if err != nil {
			return nil, err
		}
		if err := verify(conn, key); err != nil || ctx.Err() != nil {
			conn.Close()
			return nil, failedProof
		}
		return conn, nil
	}
}

func verify(c net.Conn, key []byte) error {
	if err := c.SetDeadline(time.Now().Add(4 * time.Second)); err != nil {
		return err
	}
	var challenge [32]byte
	rand.Read(challenge[:])
	nonce := base64.RawURLEncoding.EncodeToString(challenge[:])
	if _, err := fmt.Fprintf(c, "GET /internal/proof/%s HTTP/1.1\r\nHost: %s\r\nConnection: keep-alive\r\n\r\n", nonce, loopback); err != nil {
		return err
	}
	reader := bufio.NewReader(io.LimitReader(c, 16384))
	resp, err := http.ReadResponse(reader, &http.Request{Method: "GET"})
	if err != nil || resp.StatusCode != 200 || resp.Close || resp.Proto != "HTTP/1.1" {
		return failedProof
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 44))
	if err != nil || len(body) != 43 || reader.Buffered() != 0 {
		return failedProof
	}
	if err := resp.Body.Close(); err != nil {
		return err
	}
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte(nonce))
	if !hmac.Equal(body, []byte(base64.RawURLEncoding.EncodeToString(mac.Sum(nil)))) {
		return failedProof
	}
	return c.SetDeadline(time.Time{})
}
