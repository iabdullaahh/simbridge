package io.github.sparkcyf.voicesipagent.app.acme;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;

/** Builds a PKCS#10 certificate request (DER) for one DNS name, signed with an RSA key. */
public final class Csr {
    private Csr() {}

    public static byte[] build(String dnsName, KeyPair rsaKey) throws Exception {
        byte[] cn = tlv(0x30, cat(oid("2.5.4.3"), tlv(0x0c, dnsName.getBytes(StandardCharsets.UTF_8))));
        byte[] name = tlv(0x30, tlv(0x31, cn));
        byte[] san = tlv(0x30, tlv(0x82, dnsName.getBytes(StandardCharsets.US_ASCII)));      // GeneralNames { dNSName }
        byte[] ext = tlv(0x30, cat(oid("2.5.29.17"), tlv(0x04, san)));                        // Extension subjectAltName
        byte[] extReq = tlv(0x30, cat(oid("1.2.840.113549.1.9.14"), tlv(0x31, tlv(0x30, ext))));
        byte[] info = tlv(0x30, cat(
            new byte[] {0x02, 0x01, 0x00},                 // version 0
            name,
            rsaKey.getPublic().getEncoded(),               // SubjectPublicKeyInfo
            tlv(0xa0, extReq)));                           // [0] attributes
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(rsaKey.getPrivate());
        sig.update(info);
        byte[] s = sig.sign();
        byte[] alg = tlv(0x30, cat(oid("1.2.840.113549.1.1.11"), new byte[] {0x05, 0x00}));
        return tlv(0x30, cat(info, alg, tlv(0x03, cat(new byte[] {0}, s))));
    }

    static byte[] oid(String dotted) {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * 40 + Integer.parseInt(p[1]));
        for (int k = 2; k < p.length; k++) {
            long v = Long.parseLong(p[k]);
            byte[] tmp = new byte[10];
            int n = 0;
            do { tmp[n++] = (byte) (v & 0x7f); v >>= 7; } while (v > 0);
            for (int j = n - 1; j >= 0; j--) o.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, o.toByteArray());
    }

    static byte[] tlv(int tag, byte[] v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int len = v.length;
        if (len < 0x80) o.write(len);
        else if (len < 0x100) { o.write(0x81); o.write(len); }
        else if (len < 0x10000) { o.write(0x82); o.write(len >> 8); o.write(len); }
        else { o.write(0x83); o.write(len >> 16); o.write(len >> 8); o.write(len); }
        o.write(v, 0, v.length);
        return o.toByteArray();
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }
}
