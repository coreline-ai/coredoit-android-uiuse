package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"net"
	"time"
)

// Exercise both possession of the private key and client-side trust checks.
// The handshake uses an in-memory connection; it does not probe public routing.
func verifyTLS(parent context.Context, host string, pair tls.Certificate, roots *x509.CertPool) bool {
	ctx, cancel := context.WithTimeout(parent, 10*time.Second)
	defer cancel()
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	server := tls.Server(a, &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12, NextProtos: []string{"http/1.1"}})
	client := tls.Client(b, &tls.Config{ServerName: host, RootCAs: roots, MinVersion: tls.VersionTLS12, NextProtos: []string{"http/1.1"}})
	done := make(chan error, 1)
	go func() { done <- server.HandshakeContext(ctx) }()
	if client.HandshakeContext(ctx) != nil {
		return false
	}
	return <-done == nil && client.ConnectionState().NegotiatedProtocol == "http/1.1"
}
