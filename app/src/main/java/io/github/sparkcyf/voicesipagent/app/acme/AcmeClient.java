package io.github.sparkcyf.voicesipagent.app.acme;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * A small RFC 8555 (ACME) client: one account, one DNS name, the dns-01 challenge. Enough to get
 * a Let's Encrypt certificate for a DuckDNS name so that SIP apps (Linphone) trust the gateway
 * without any "don't verify" setting.
 */
public final class AcmeClient {
    public static final String LETS_ENCRYPT = "https://acme-v02.api.letsencrypt.org/directory";

    /** Publishes and removes the _acme-challenge TXT record. */
    public interface DnsTxt {
        void set(String fqdn, String value) throws Exception;
        void clear(String fqdn) throws Exception;
    }

    public interface Log { void log(String msg); }

    public static final class AcmeException extends Exception {
        public AcmeException(String m) { super(m); }
    }

    private final String directoryUrl;
    private final KeyPair accountKey;          // EC P-256
    private final SSLSocketFactory sslFactory;  // null = system trust (tests pass Pebble's CA)
    private final Log log;
    private Map<String, Object> dir;
    private String nonce;
    private String kid;

    /** How long to wait after publishing the TXT record before asking the CA to check it. */
    public long dnsWaitMs = 60_000;
    public long pollMs = 3_000;
    public int pollTries = 60;

    public AcmeClient(String directoryUrl, KeyPair accountKey, SSLSocketFactory sslFactory, Log log) {
        this.directoryUrl = directoryUrl;
        this.accountKey = accountKey;
        this.sslFactory = sslFactory;
        this.log = log != null ? log : m -> {};
    }

    /** Issues a certificate for [domain]; returns the PEM chain (leaf first). */
    @SuppressWarnings("unchecked")
    public String issue(String domain, KeyPair domainKey, DnsTxt dns) throws Exception {
        loadDirectory();
        register();
        Resp order = post(str(dir, "newOrder"),
            "{\"identifiers\":[{\"type\":\"dns\",\"value\":" + Json.quote(domain) + "}]}");
        if (order.code != 201) throw fail("new order", order);
        String orderUrl = order.location;
        Map<String, Object> o = order.json();
        String txtName = "_acme-challenge." + domain;
        boolean published = false;
        try {
            for (Object a : (List<Object>) o.get("authorizations")) {
                String authzUrl = (String) a;
                Map<String, Object> authz = postAsGet(authzUrl).json();
                if ("valid".equals(authz.get("status"))) continue;
                Map<String, Object> ch = null;
                for (Object c : (List<Object>) authz.get("challenges")) {
                    Map<String, Object> m = (Map<String, Object>) c;
                    if ("dns-01".equals(m.get("type"))) ch = m;
                }
                if (ch == null) throw new AcmeException("the CA offered no dns-01 challenge");
                String keyAuth = str(ch, "token") + "." + thumbprint();
                String txt = b64(sha256(keyAuth.getBytes(StandardCharsets.US_ASCII)));
                log.log("publishing DNS record for " + domain);
                dns.set(txtName, txt);
                published = true;
                if (dnsWaitMs > 0) { log.log("waiting " + dnsWaitMs / 1000 + " s for DNS"); Thread.sleep(dnsWaitMs); }
                Resp r = post(str(ch, "url"), "{}");
                if (r.code >= 400) throw fail("challenge", r);
                log.log("Let's Encrypt is checking the DNS record");
                Map<String, Object> done = poll(authzUrl, "valid", "invalid");
                if (!"valid".equals(done.get("status"))) throw new AcmeException("DNS check failed: " + challengeError(done));
            }
            KeyPairHolder.check(domainKey);
            byte[] csr = Csr.build(domain, domainKey);
            Resp fin = post(str(o, "finalize"), "{\"csr\":" + Json.quote(b64(csr)) + "}");
            if (fin.code >= 400) throw fail("finalize", fin);
            Map<String, Object> ready = poll(orderUrl, "valid", "invalid");
            if (!"valid".equals(ready.get("status"))) throw new AcmeException("order " + ready.get("status"));
            Resp cert = post(str(ready, "certificate"), null, false, "application/pem-certificate-chain");
            if (cert.code != 200) throw fail("download", cert);
            log.log("certificate issued for " + domain);
            return cert.body;
        } finally {
            if (published) try { dns.clear(txtName); } catch (Exception e) { log.log("could not clear DNS record: " + e.getMessage()); }
        }
    }

    // ------------------------------------------------------------ protocol

    private void loadDirectory() throws Exception {
        Resp r = request(directoryUrl, null, null);
        if (r.code != 200) throw fail("directory", r);
        dir = r.json();
    }

    private void register() throws Exception {
        Resp r = post(str(dir, "newAccount"), "{\"termsOfServiceAgreed\":true}", true);
        if (r.code != 200 && r.code != 201) throw fail("account", r);
        kid = r.location;
        if (kid == null) throw new AcmeException("account: no Location");
    }

    private Map<String, Object> poll(String url, String okStatus, String badStatus) throws Exception {
        for (int k = 0; k < pollTries; k++) {
            Map<String, Object> m = postAsGet(url).json();
            Object st = m.get("status");
            if (okStatus.equals(st) || badStatus.equals(st)) return m;
            Thread.sleep(pollMs);
        }
        throw new AcmeException("timed out waiting for " + url);
    }

    @SuppressWarnings("unchecked")
    private static String challengeError(Map<String, Object> authz) {
        Object chs = authz.get("challenges");
        if (chs instanceof List) for (Object c : (List<Object>) chs) {
            Object e = ((Map<String, Object>) c).get("error");
            if (e instanceof Map) return String.valueOf(((Map<String, Object>) e).get("detail"));
        }
        return String.valueOf(authz.get("status"));
    }

    private Resp postAsGet(String url) throws Exception {
        Resp r = post(url, null);
        if (r.code >= 400) throw fail("fetch", r);
        return r;
    }

    private Resp post(String url, String payload) throws Exception { return post(url, payload, false, null); }

    private Resp post(String url, String payload, boolean useJwk) throws Exception { return post(url, payload, useJwk, null); }

    /** Signed POST; [payload] null = POST-as-GET. Retries a rejected nonce, as RFC 8555 asks. */
    private Resp post(String url, String payload, boolean useJwk, String accept) throws Exception {
        Resp r = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            r = request(url, signed(url, payload == null ? "" : payload, useJwk), accept);
            if (r.code == 400 && r.body.contains("urn:ietf:params:acme:error:badNonce")) continue;
            return r;
        }
        return r;
    }

    private String signed(String url, String payload, boolean useJwk) throws Exception {
        if (nonce == null) fetchNonce();
        String key = useJwk ? "\"jwk\":" + jwk() : "\"kid\":" + Json.quote(kid);
        String prot = b64(("{\"alg\":\"ES256\"," + key + ",\"nonce\":" + Json.quote(nonce) + ",\"url\":" + Json.quote(url) + "}")
            .getBytes(StandardCharsets.UTF_8));
        nonce = null;
        String pay = payload.isEmpty() ? "" : b64(payload.getBytes(StandardCharsets.UTF_8));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(accountKey.getPrivate());
        s.update((prot + "." + pay).getBytes(StandardCharsets.US_ASCII));
        String sig = b64(derToRaw(s.sign(), 32));
        return "{\"protected\":" + Json.quote(prot) + ",\"payload\":" + Json.quote(pay) + ",\"signature\":" + Json.quote(sig) + "}";
    }

    private void fetchNonce() throws Exception {
        HttpURLConnection c = open(str(dir, "newNonce"));
        c.setRequestMethod("HEAD");
        c.getResponseCode();
        nonce = c.getHeaderField("Replay-Nonce");
        c.disconnect();
        if (nonce == null) throw new AcmeException("no nonce from the CA");
    }

    private String jwk() {
        ECPublicKey k = (ECPublicKey) accountKey.getPublic();
        return "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + b64(unsigned(k.getW().getAffineX(), 32))
            + "\",\"y\":\"" + b64(unsigned(k.getW().getAffineY(), 32)) + "\"}";
    }

    /** RFC 7638 thumbprint: the jwk above already has the required member order and no spaces. */
    private String thumbprint() throws Exception { return b64(sha256(jwk().getBytes(StandardCharsets.UTF_8))); }

    // ------------------------------------------------------------ HTTP

    static final class Resp {
        int code; String body; String location;
        Map<String, Object> json() { return Json.obj(body); }
    }

    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (sslFactory != null && c instanceof HttpsURLConnection) ((HttpsURLConnection) c).setSSLSocketFactory(sslFactory);
        c.setConnectTimeout(20_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("User-Agent", "SimBridge-Gateway-ACME/1");
        return c;
    }

    private Resp request(String url, String body, String accept) throws Exception {
        HttpURLConnection c = open(url);
        try {
            if (accept != null) c.setRequestProperty("Accept", accept);
            if (body != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/jose+json");
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = c.getOutputStream()) { os.write(b); }
            }
            Resp r = new Resp();
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = in == null ? "" : readAll(in);
            r.location = c.getHeaderField("Location");
            String n = c.getHeaderField("Replay-Nonce");
            if (n != null) nonce = n;
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) o.write(buf, 0, n);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static AcmeException fail(String step, Resp r) {
        String detail = r.body;
        try { Object d = Json.obj(r.body).get("detail"); if (d != null) detail = d.toString(); } catch (Exception ignored) {}
        if (detail.length() > 300) detail = detail.substring(0, 300);
        return new AcmeException(step + " failed (HTTP " + r.code + "): " + detail);
    }

    private static String str(Map<String, Object> m, String k) throws AcmeException {
        Object v = m.get(k);
        if (!(v instanceof String)) throw new AcmeException("missing '" + k + "' in CA reply");
        return (String) v;
    }

    // ------------------------------------------------------------ crypto helpers

    static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    static byte[] sha256(byte[] b) throws Exception { return MessageDigest.getInstance("SHA-256").digest(b); }

    static byte[] unsigned(BigInteger v, int len) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[len];
        int copy = Math.min(b.length, len);
        System.arraycopy(b, b.length - copy, out, len - copy, copy);
        return out;
    }

    /** ECDSA signature DER (SEQUENCE { r, s }) to JOSE R||S. */
    static byte[] derToRaw(byte[] der, int n) {
        int p = 2;
        if ((der[1] & 0xff) == 0x81) p = 3;
        int rLen = der[p + 1] & 0xff;
        BigInteger r = new BigInteger(1, java.util.Arrays.copyOfRange(der, p + 2, p + 2 + rLen));
        int q = p + 2 + rLen;
        int sLen = der[q + 1] & 0xff;
        BigInteger s = new BigInteger(1, java.util.Arrays.copyOfRange(der, q + 2, q + 2 + sLen));
        byte[] out = new byte[2 * n];
        System.arraycopy(unsigned(r, n), 0, out, 0, n);
        System.arraycopy(unsigned(s, n), 0, out, n, n);
        return out;
    }

    /** Guards against a wrong key type reaching the CSR builder. */
    static final class KeyPairHolder {
        static void check(KeyPair k) throws AcmeException {
            if (!"RSA".equals(k.getPublic().getAlgorithm())) throw new AcmeException("domain key must be RSA");
        }
    }
}
