// AuraVPN LAN TEST PEER. A real WireGuard endpoint (wireguard-go) running entirely in user space (netstack),
// so it needs no root, no TUN device and no firewall changes beyond one UDP port. It is NOT a production node:
// it has no route to the internet. Inside the tunnel it serves:
//   - HTTP on 10.66.1.1:80   /whoami, /api/v1/whoami -> {"ip":"<client tunnel address>"}
//   - DNS on 10.66.1.1:53    answers every A query with 10.66.1.1 and counts queries (proves DNS goes through the tunnel)
// On the host it serves the node-agent API (HMAC-signed, same protocol as backend/node-agent) and /stats on loopback.
package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/curve25519"
	"golang.org/x/net/dns/dnsmessage"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

var (
	wgPort   = flag.Int("wg-port", 51820, "UDP port for WireGuard")
	agentAddr = flag.String("agent", "127.0.0.1:8443", "node-agent API listen address (host side)")
	statsAddr = flag.String("stats", "127.0.0.1:8444", "stats listen address (host side)")
	gateway  = flag.String("gateway", "10.66.1.1", "tunnel gateway address")
	keyFile  = flag.String("key-file", "peer.key", "file holding the base64 private key (created if missing)")
	secretFile = flag.String("secret-file", "agent.secret", "file holding the agent shared secret")
	outFile  = flag.String("out", "peer.json", "where to write the public key for the control plane")
	extraAddr = flag.String("extra-addr", "", "optional extra address owned by the in-tunnel stack; TCP :8080 to it is proxied to the host control plane (simulates an internet exit for the control plane only)")
	proxyTo  = flag.String("proxy-to", "127.0.0.1:8080", "host address the in-tunnel :8080 proxy forwards to")
)

var (
	mu          sync.Mutex
	dnsQueries  []string
	httpHits    = map[string]int{}
)

func hexKey(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(raw) != 32 { return "", fmt.Errorf("bad key") }
	return hex.EncodeToString(raw), nil
}

func loadOrCreateKey(path string) (priv [32]byte, pub [32]byte) {
	if b, err := os.ReadFile(path); err == nil {
		raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(b)))
		if err == nil && len(raw) == 32 { copy(priv[:], raw) }
	}
	if priv == ([32]byte{}) {
		if _, err := rand.Read(priv[:]); err != nil { log.Fatal(err) }
		priv[0] &= 248; priv[31] = (priv[31] & 127) | 64
		if err := os.WriteFile(path, []byte(base64.StdEncoding.EncodeToString(priv[:])), 0600); err != nil { log.Fatal(err) }
	}
	p, err := curve25519.X25519(priv[:], curve25519.Basepoint)
	if err != nil { log.Fatal(err) }
	copy(pub[:], p)
	return
}

func sign(secret []byte, method, uri, ts string, body []byte) string {
	h := hmac.New(sha256.New, secret)
	h.Write([]byte(strings.ToUpper(method) + "\n" + uri + "\n" + ts + "\n"))
	d := sha256.Sum256(body)
	h.Write(d[:])
	return hex.EncodeToString(h.Sum(nil))
}

func main() {
	flag.Parse()
	priv, pub := loadOrCreateKey(*keyFile)
	secret, err := os.ReadFile(*secretFile)
	if err != nil || len(strings.TrimSpace(string(secret))) < 32 { log.Fatal("agent secret file missing or shorter than 32 bytes") }
	secretB := []byte(strings.TrimSpace(string(secret)))
	gw := netip.MustParseAddr(*gateway)

	addrs := []netip.Addr{gw}
	if *extraAddr != "" { addrs = append(addrs, netip.MustParseAddr(*extraAddr)) }
	tun, tnet, err := netstack.CreateNetTUN(addrs, []netip.Addr{gw}, 1280)
	if err != nil { log.Fatal(err) }
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "wg: "))
	if err := dev.IpcSet(fmt.Sprintf("private_key=%s\nlisten_port=%d\n", hex.EncodeToString(priv[:]), *wgPort)); err != nil { log.Fatal(err) }
	if err := dev.Up(); err != nil { log.Fatal(err) }
	pubB64 := base64.StdEncoding.EncodeToString(pub[:])
	if err := os.WriteFile(*outFile, []byte(fmt.Sprintf(`{"publicKey":"%s","wgPort":%d}`, pubB64, *wgPort)), 0644); err != nil { log.Fatal(err) }
	log.Printf("test peer up: WireGuard UDP :%d public key %s", *wgPort, pubB64)

	// --- in-tunnel HTTP
	ln, err := tnet.ListenTCP(&net.TCPAddr{Port: 80})
	if err != nil { log.Fatal(err) }
	mux := http.NewServeMux()
	who := func(w http.ResponseWriter, r *http.Request) {
		host, _, _ := net.SplitHostPort(r.RemoteAddr)
		mu.Lock(); httpHits[r.URL.Path]++; mu.Unlock()
		w.Header().Set("Content-Type", "application/json"); w.Header().Set("Cache-Control", "no-store")
		fmt.Fprintf(w, `{"ip":"%s"}`, host)
	}
	mux.HandleFunc("/whoami", who); mux.HandleFunc("/api/v1/whoami", who)
	mux.HandleFunc("/bulk", func(w http.ResponseWriter, r *http.Request) { // throughput test: /bulk?mb=N streams N MiB of zeros
		mb, _ := strconv.Atoi(r.URL.Query().Get("mb")); if mb < 1 || mb > 512 { mb = 16 }
		w.Header().Set("Content-Length", strconv.Itoa(mb<<20)); chunk := make([]byte, 64<<10)
		for i := 0; i < (mb<<20)/len(chunk); i++ { if _, err := w.Write(chunk); err != nil { return } }
	})
	go http.Serve(ln, mux)

	if *extraAddr != "" {
		pl, err := tnet.ListenTCP(&net.TCPAddr{Port: 8080})
		if err != nil { log.Fatal(err) }
		go func() {
			for {
				c, err := pl.Accept(); if err != nil { return }
				go func(c net.Conn) {
					defer c.Close()
					up, err := net.DialTimeout("tcp", *proxyTo, 5*time.Second); if err != nil { return }
					defer up.Close()
					done := make(chan struct{}, 2)
					go func() { io.Copy(up, c); done <- struct{}{} }()
					go func() { io.Copy(c, up); done <- struct{}{} }()
					<-done
				}(c)
			}
		}()
		log.Printf("in-tunnel proxy: %s:8080 -> %s", *extraAddr, *proxyTo)
	}

	// --- in-tunnel DNS
	pc, err := tnet.ListenUDPAddrPort(netip.AddrPortFrom(gw, 53))
	if err != nil { log.Fatal(err) }
	go func() {
		buf := make([]byte, 1500)
		for {
			n, addr, err := pc.ReadFrom(buf)
			if err != nil { return }
			var p dnsmessage.Parser
			h, err := p.Start(buf[:n]); if err != nil { continue }
			q, err := p.Question(); if err != nil { continue }
			mu.Lock(); dnsQueries = append(dnsQueries, q.Name.String()); if len(dnsQueries) > 200 { dnsQueries = dnsQueries[1:] }; mu.Unlock()
			b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: h.ID, Response: true, Authoritative: true, RecursionAvailable: true})
			b.EnableCompression(); _ = b.StartQuestions(); _ = b.Question(q); _ = b.StartAnswers()
			if q.Type == dnsmessage.TypeA {
				_ = b.AResource(dnsmessage.ResourceHeader{Name: q.Name, Class: dnsmessage.ClassINET, TTL: 30}, dnsmessage.AResource{A: gw.As4()})
			}
			out, err := b.Finish(); if err == nil { pc.WriteTo(out, addr) }
		}
	}()

	// --- host-side node-agent API (HMAC, same scheme as backend/node-agent)
	agent := http.NewServeMux()
	auth := func(w http.ResponseWriter, r *http.Request) ([]byte, bool) {
		body, _ := io.ReadAll(io.LimitReader(r.Body, 16*1024))
		ts := r.Header.Get("X-Aura-Timestamp"); sig := r.Header.Get("X-Aura-Signature")
		t, err := strconv.ParseInt(ts, 10, 64)
		d := time.Now().Unix() - t; if d < 0 { d = -d }
		if err != nil || d > 60 || !hmac.Equal([]byte(sign(secretB, r.Method, r.URL.RequestURI(), ts, body)), []byte(strings.ToLower(sig))) {
			http.Error(w, `{"error":"UNAUTHORIZED","message":"bad signature"}`, 401); return nil, false
		}
		return body, true
	}
	agent.HandleFunc("/v1/peers", func(w http.ResponseWriter, r *http.Request) {
		body, ok := auth(w, r); if !ok { return }
		switch r.Method {
		case http.MethodPost:
			var req struct{ PublicKey string `json:"publicKey"`; AllowedIps []string `json:"allowedIps"` }
			if json.Unmarshal(body, &req) != nil || len(req.AllowedIps) == 0 { http.Error(w, "bad request", 400); return }
			hk, err := hexKey(req.PublicKey); if err != nil { http.Error(w, "bad key", 400); return }
			cfg := "public_key=" + hk + "\nreplace_allowed_ips=true\n"
			for _, ip := range req.AllowedIps { if _, err := netip.ParsePrefix(ip); err != nil { http.Error(w, "bad ip", 400); return }; cfg += "allowed_ip=" + ip + "\n" }
			if err := dev.IpcSet(cfg); err != nil { http.Error(w, "wg error", 502); return }
			log.Printf("peer added %s... %v", req.PublicKey[:8], req.AllowedIps); w.WriteHeader(204)
		case http.MethodDelete:
			hk, err := hexKey(r.URL.Query().Get("key")); if err != nil { http.Error(w, "bad key", 400); return }
			if err := dev.IpcSet("public_key=" + hk + "\nremove=true\n"); err != nil { http.Error(w, "wg error", 502); return }
			log.Printf("peer removed %s...", r.URL.Query().Get("key")[:8]); w.WriteHeader(204)
		default: http.Error(w, "method", 405)
		}
	})
	agent.HandleFunc("/v1/status", func(w http.ResponseWriter, r *http.Request) {
		if _, ok := auth(w, r); !ok { return }
		w.Header().Set("Content-Type", "application/json"); json.NewEncoder(w).Encode(peerStatus(dev))
	})
	go func() { log.Fatal(http.ListenAndServe(*agentAddr, agent)) }()

	// --- host-side stats (loopback) for the test harness
	st := http.NewServeMux()
	st.HandleFunc("/stats", func(w http.ResponseWriter, r *http.Request) {
		mu.Lock(); defer mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{"dnsQueries": len(dnsQueries), "dnsNames": dnsQueries, "httpHits": httpHits, "peers": peerStatus(dev)})
	})
	log.Printf("agent API %s, stats %s", *agentAddr, *statsAddr)
	log.Fatal(http.ListenAndServe(*statsAddr, st))
}

type peerStat struct{ PublicKey string `json:"publicKey"`; LatestHandshake int64 `json:"latestHandshake"`; RxBytes int64 `json:"rxBytes"`; TxBytes int64 `json:"txBytes"` }

func peerStatus(dev *device.Device) map[string]any {
	out, err := dev.IpcGet()
	peers := []peerStat{}
	if err == nil {
		var cur *peerStat
		for _, l := range strings.Split(out, "\n") {
			k, v, ok := strings.Cut(l, "="); if !ok { continue }
			switch k {
			case "public_key":
				raw, _ := hex.DecodeString(v); peers = append(peers, peerStat{PublicKey: base64.StdEncoding.EncodeToString(raw)}); cur = &peers[len(peers)-1]
			case "last_handshake_time_sec": if cur != nil { cur.LatestHandshake, _ = strconv.ParseInt(v, 10, 64) }
			case "rx_bytes": if cur != nil { cur.RxBytes, _ = strconv.ParseInt(v, 10, 64) }
			case "tx_bytes": if cur != nil { cur.TxBytes, _ = strconv.ParseInt(v, 10, 64) }
			}
		}
	}
	return map[string]any{"interfaceUp": err == nil, "peerCount": len(peers), "peers": peers, "agentVersion": "testpeer-0.1"}
}
