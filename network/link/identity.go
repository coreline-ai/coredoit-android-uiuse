// Package link connects a computer and a device that already know each other's public key. Both programs use it.
// The keys are the only identity: names and addresses are hints for finding the other side, never proof of it.
package link

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"errors"
	"math/big"
	"time"
)

// Requests are plain HTTP/1.1. This link's own version is compared in the first one, which can say which side is older.
const (
	alpn = "http/1.1"
	// meeting is the protocol of two sides that do not know each other yet. Neither end takes it for the other one.
	meeting = "coredoit-pair"
)

var (
	// ErrWrongDevice means that something else answered at the saved address, or the device has a new identity.
	ErrWrongDevice = errors.New("another device answered")
	// ErrNotSaved means that the device closed the connection because it does not know this computer.
	ErrNotSaved = errors.New("the device does not know this computer")
	errKey      = errors.New("invalid public key")
)

// PublicKey names one device or computer.
type PublicKey [ed25519.PublicKeySize]byte

func (k PublicKey) String() string { return base64.RawURLEncoding.EncodeToString(k[:]) }

func (k PublicKey) equal(other PublicKey) bool {
	return subtle.ConstantTimeCompare(k[:], other[:]) == 1
}

// ParsePublicKey accepts only the exact form that String returns.
func ParsePublicKey(text string) (PublicKey, error) {
	var k PublicKey
	raw, err := base64.RawURLEncoding.Strict().DecodeString(text)
	if err != nil || len(raw) != len(k) {
		return k, errKey
	}
	copy(k[:], raw)
	if k.String() != text { // the decoder skips line breaks
		return PublicKey{}, errKey
	}
	return k, nil
}

// Identity is this side's private key. It is made once, by [NewSeed], and kept by the app in its own protected storage.
type Identity struct {
	public PublicKey
	cert   tls.Certificate
}

// NewSeed returns the secret from which NewIdentity always makes the same key.
func NewSeed() ([]byte, error) {
	seed := make([]byte, ed25519.SeedSize)
	_, err := rand.Read(seed)
	return seed, err
}

func NewIdentity(seed []byte) (*Identity, error) {
	if len(seed) != ed25519.SeedSize {
		return nil, errors.New("invalid identity seed")
	}
	key := ed25519.NewKeyFromSeed(seed)
	// TLS needs a certificate around the key. Nothing in it is looked at but the key, and it names nobody.
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "coredoit"},
		NotBefore:    time.Unix(0, 0),
		NotAfter:     time.Date(9999, 12, 31, 23, 59, 59, 0, time.UTC),
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, key.Public(), key)
	if err != nil {
		return nil, err
	}
	id := &Identity{cert: tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}}
	copy(id.public[:], key.Public().(ed25519.PublicKey))
	return id, nil
}

func (i *Identity) Public() PublicKey { return i.public }

// peer returns the key the other side has just proved to hold.
func peer(state tls.ConnectionState, protocol string) (PublicKey, error) {
	var k PublicKey
	if state.Version != tls.VersionTLS13 || state.NegotiatedProtocol != protocol || len(state.PeerCertificates) != 1 {
		return k, errKey
	}
	raw, ok := state.PeerCertificates[0].PublicKey.(ed25519.PublicKey)
	if !ok || len(raw) != len(k) {
		return k, errKey
	}
	copy(k[:], raw)
	return k, nil
}

func (i *Identity) config(protocol string, check func(PublicKey) error) *tls.Config {
	return &tls.Config{
		Certificates: []tls.Certificate{i.cert},
		MinVersion:   tls.VersionTLS13,
		NextProtos:   []string{protocol},
		// No authority vouches for these keys. VerifyConnection is the check, and TLS itself still makes
		// the other side prove that it holds the private key.
		InsecureSkipVerify: true,
		ClientAuth:         tls.RequireAnyClientCert,
		VerifyConnection: func(state tls.ConnectionState) error {
			key, err := peer(state, protocol)
			if err != nil {
				return ErrWrongDevice
			}
			return check(key)
		},
		// A resumed connection would skip the certificates.
		SessionTicketsDisabled: true,
	}
}

// Client is the computer's side. The handshake fails unless exactly this device answers.
func (i *Identity) Client(device PublicKey) *tls.Config {
	return i.config(alpn, func(key PublicKey) error {
		if !key.equal(device) {
			return ErrWrongDevice
		}
		return nil
	})
}

// Server is the device's side. A computer that saved does not accept is turned away before it can ask anything.
func (i *Identity) Server(saved func(PublicKey) bool) *tls.Config {
	return i.config(alpn, func(key PublicKey) error {
		if !saved(key) {
			return ErrNotSaved
		}
		return nil
	})
}

// Peer is the computer behind a request that the device's server received over TLS.
func Peer(state *tls.ConnectionState) (PublicKey, error) {
	if state == nil || !state.HandshakeComplete {
		return PublicKey{}, errKey
	}
	return peer(*state, alpn)
}

// Meet is for either side of a first meeting. It takes any key: only what follows on this connection can tell whose
// it is. A connection made this way is never good for anything else.
func (i *Identity) Meet() *tls.Config {
	return i.config(meeting, func(PublicKey) error { return nil })
}

// Met is the other side of a connection made with Meet, and a value that only the two ends of just this connection
// share. Somebody who sits in the middle has two connections, and they differ in it.
func Met(state tls.ConnectionState) (key PublicKey, channel []byte, err error) {
	if !state.HandshakeComplete {
		return key, nil, errKey
	}
	if key, err = peer(state, meeting); err != nil {
		return key, nil, err
	}
	channel, err = state.ExportKeyingMaterial("EXPORTER-coredoit-pair", nil, 32)
	return key, channel, err
}
