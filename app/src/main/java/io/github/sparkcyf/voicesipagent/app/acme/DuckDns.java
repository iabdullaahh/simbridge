package io.github.sparkcyf.voicesipagent.app.acme;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * DuckDNS (free dynamic DNS): sets the TXT record for the ACME dns-01 challenge and the
 * name's address. DuckDNS answers the TXT for every name under the subdomain, including
 * _acme-challenge.&lt;name&gt;.duckdns.org.
 */
public final class DuckDns implements AcmeClient.DnsTxt {
    private final String subdomain;
    private final String token;

    /** [name]: "myname" or "myname.duckdns.org". */
    public DuckDns(String name, String token) {
        this.subdomain = sub(name);
        this.token = token.trim();
    }

    public static String sub(String name) {
        String n = name.trim().toLowerCase();
        if (n.endsWith(".duckdns.org")) n = n.substring(0, n.length() - ".duckdns.org".length());
        return n;
    }

    public static String fqdn(String name) { return sub(name) + ".duckdns.org"; }

    @Override public void set(String fqdn, String value) throws Exception { call("&txt=" + enc(value)); }

    @Override public void clear(String fqdn) throws Exception { call("&txt=removed&clear=true"); }

    /** Points the name at [ip] (an IPv4 address the iPhone can reach). */
    public void setAddress(String ip) throws Exception { call("&ip=" + enc(ip)); }

    private void call(String extra) throws Exception {
        String url = "https://www.duckdns.org/update?domains=" + enc(subdomain) + "&token=" + enc(token) + extra + "&verbose=true";
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20_000);
        c.setReadTimeout(20_000);
        try {
            int code = c.getResponseCode();
            String body;
            try (InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream()) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                if (in != null) { byte[] b = new byte[2048]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); }
                body = new String(o.toByteArray(), StandardCharsets.UTF_8).trim();
            }
            if (code != 200 || !body.startsWith("OK"))
                throw new AcmeClient.AcmeException("DuckDNS refused the update (check the name and token)");
        } finally {
            c.disconnect();
        }
    }

    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }
}
