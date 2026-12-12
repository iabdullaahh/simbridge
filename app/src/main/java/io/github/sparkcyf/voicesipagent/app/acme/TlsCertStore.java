package io.github.sparkcyf.voicesipagent.app.acme;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Files in the app's private storage: the ACME account key (EC), the certificate's key (RSA,
 * so the chain ends at ISRG Root X1, which every SIP app trusts) and the issued chain.
 */
public final class TlsCertStore {
    private final File dir;

    public TlsCertStore(File dir) {
        this.dir = dir;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
    }

    public KeyPair accountKey() throws Exception { return loadOrCreate("acme-account", "EC"); }

    public KeyPair domainKey() throws Exception { return loadOrCreate("domain", "RSA"); }

    /** A fresh certificate key for each issue: an old key is never reused for a new chain. */
    public KeyPair newDomainKey() throws Exception {
        KeyPair k = generate("RSA");
        write("domain.next.key", k.getPrivate().getEncoded());
        write("domain.next.pub", k.getPublic().getEncoded());
        return k;
    }

    /** Saves the chain issued for the key from [newDomainKey] and makes both current. */
    public void saveChain(String pem, String domain) throws Exception {
        List<X509Certificate> chain = parse(pem);
        if (chain.isEmpty()) throw new AcmeClient.AcmeException("empty certificate chain");
        File nk = new File(dir, "domain.next.key"), np = new File(dir, "domain.next.pub");
        if (nk.exists() && np.exists()) {
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(np.toPath())));
            if (!pub.equals(chain.get(0).getPublicKey())) throw new AcmeClient.AcmeException("certificate does not match its key");
            replace(nk, new File(dir, "domain.key"));
            replace(np, new File(dir, "domain.pub"));
        }
        write("chain.pem", pem.getBytes(StandardCharsets.US_ASCII));
        write("domain.txt", domain.getBytes(StandardCharsets.UTF_8));
    }

    public boolean hasCert() { return new File(dir, "chain.pem").exists() && new File(dir, "domain.key").exists(); }

    public String domain() {
        try { return new String(Files.readAllBytes(new File(dir, "domain.txt").toPath()), StandardCharsets.UTF_8).trim(); }
        catch (Exception e) { return null; }
    }

    public X509Certificate[] chain() throws Exception {
        List<X509Certificate> l = parse(new String(Files.readAllBytes(new File(dir, "chain.pem").toPath()), StandardCharsets.US_ASCII));
        return l.toArray(new X509Certificate[0]);
    }

    /** Expiry of the leaf, or 0 when there is no certificate. */
    public long notAfter() {
        try { return chain()[0].getNotAfter().getTime(); } catch (Exception e) { return 0; }
    }

    /** True when there is no certificate or less than a third of its lifetime is left. */
    public boolean needsRenewal(long now) {
        try {
            X509Certificate leaf = chain()[0];
            long start = leaf.getNotBefore().getTime(), end = leaf.getNotAfter().getTime();
            return now > end - (end - start) / 3;
        } catch (Exception e) {
            return true;
        }
    }

    public void delete() {
        for (String f : new String[] {"chain.pem", "domain.txt", "domain.key", "domain.pub", "domain.next.key", "domain.next.pub"})
            //noinspection ResultOfMethodCallIgnored
            new File(dir, f).delete();
    }

    /** A server SSLContext presenting the issued chain. */
    public SSLContext serverContext() throws Exception {
        X509Certificate[] chain = chain();
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(
            new PKCS8EncodedKeySpec(Files.readAllBytes(new File(dir, "domain.key").toPath())));
        char[] pw = "simbridge".toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("le", key, pw, chain);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pw);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    // ------------------------------------------------------------ helpers

    private KeyPair loadOrCreate(String name, String alg) throws Exception {
        File priv = new File(dir, name + ".key"), pub = new File(dir, name + ".pub");
        if (priv.exists() && pub.exists()) {
            KeyFactory f = KeyFactory.getInstance(alg);
            return new KeyPair(f.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pub.toPath()))),
                f.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(priv.toPath()))));
        }
        KeyPair k = generate(alg);
        write(name + ".key", k.getPrivate().getEncoded());
        write(name + ".pub", k.getPublic().getEncoded());
        return k;
    }

    private static KeyPair generate(String alg) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance(alg);
        if ("EC".equals(alg)) g.initialize(new ECGenParameterSpec("secp256r1")); else g.initialize(2048);
        return g.generateKeyPair();
    }

    private void write(String name, byte[] data) throws Exception {
        File tmp = new File(dir, name + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); o.getFD().sync(); }
        replace(tmp, new File(dir, name));
    }

    private static void replace(File from, File to) throws Exception {
        if (!from.renameTo(to)) {
            Files.copy(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            //noinspection ResultOfMethodCallIgnored
            from.delete();
        }
    }

    static List<X509Certificate> parse(String pem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> cs = cf.generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        List<X509Certificate> out = new ArrayList<>();
        for (Certificate c : cs) out.add((X509Certificate) c);
        return out;
    }
}
