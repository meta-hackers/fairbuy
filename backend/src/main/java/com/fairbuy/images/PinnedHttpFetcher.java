package com.fairbuy.images;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.apache.hc.core5.util.Timeout;

/**
 * Apache HttpClient 5 fetcher whose DNS resolver validates that every address
 * for a host is a public IPv4 address and pins the connection to the first
 * validated address — the Java equivalent of the Node `lookup` override.
 * Redirects are never followed automatically.
 */
public class PinnedHttpFetcher implements PinnedFetcher {

  static final DnsResolver PINNING_RESOLVER = new DnsResolver() {
    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
      InetAddress[] all = InetAddress.getAllByName(host);
      List<InetAddress> ipv4 = new ArrayList<>();
      for (InetAddress addr : all) {
        if (!(addr instanceof Inet4Address)) {
          throw new UnknownHostException("Non-public or non-IPv4 address for " + host);
        }
        if (!PublicNetwork.isPublicIpv4(addr.getHostAddress())) {
          throw new UnknownHostException("Non-public address for " + host);
        }
        ipv4.add(addr);
      }
      if (ipv4.isEmpty()) throw new UnknownHostException("No addresses for " + host);
      return new InetAddress[]{ipv4.get(0)};
    }

    @Override
    public String resolveCanonicalHostname(String host) throws UnknownHostException {
      // Resolution itself is validated in resolve(); the canonical name is only
      // used for connection reuse keys, never for a second unvalidated lookup.
      return resolve(host)[0].getHostAddress();
    }
  };

  private static final CloseableHttpClient CLIENT = buildClient();

  private static CloseableHttpClient buildClient() {
    HttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
        .setDnsResolver(PINNING_RESOLVER)
        .build();
    return HttpClients.custom()
        .setConnectionManager(cm)
        .disableRedirectHandling()
        .disableContentCompression()
        .build();
  }

  @Override
  public Response fetch(String url, Map<String, String> headers, int maxBytes, Duration timeout)
      throws IOException, InterruptedException {
    var host = java.net.URI.create(url).getHost();
    var request = new BasicClassicHttpRequest("GET", url);
    headers.forEach(request::setHeader);
    request.setHeader("Host", host);
    var requestConfig = org.apache.hc.client5.http.config.RequestConfig.custom()
        .setConnectionRequestTimeout(Timeout.of(timeout))
        .setConnectTimeout(Timeout.of(timeout))
        .setResponseTimeout(Timeout.of(timeout))
        .build();
    var context = new org.apache.hc.client5.http.protocol.HttpClientContext();
    context.setRequestConfig(requestConfig);
    return CLIENT.execute(request, context, response -> handle(response, maxBytes));
  }

  private Response handle(ClassicHttpResponse response, int maxBytes) throws IOException {
    int status = response.getCode();
    String location = header(response, "Location");
    String contentType = header(response, "Content-Type");
    long contentLength = -1;
    String cl = header(response, "Content-Length");
    if (cl != null) {
      try { contentLength = Long.parseLong(cl.trim()); } catch (NumberFormatException ignored) { }
    }
    byte[] body = new byte[0];
    boolean tooLarge = contentLength > maxBytes;
    HttpEntity entity = response.getEntity();
    if (entity != null && status == 200) {
      try (InputStream in = entity.getContent()) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
          total += read;
          if (total > maxBytes) {
            tooLarge = true;
            int allowed = maxBytes - (total - read);
            if (allowed > 0 && out.size() < maxBytes) out.write(buf, 0, Math.min(allowed, read));
            break;
          }
          out.write(buf, 0, read);
        }
        body = out.toByteArray();
        if (total > maxBytes) body = truncate(body, maxBytes);
      }
    } else if (entity != null) {
      EntityUtils.consumeQuietly(entity);
    }
    return new Response(status, location, contentType == null ? "" : contentType, contentLength, body, tooLarge);
  }

  private static byte[] truncate(byte[] body, int max) {
    if (body.length <= max) return body;
    byte[] copy = new byte[max];
    System.arraycopy(body, 0, copy, 0, max);
    return copy;
  }

  private static String header(ClassicHttpResponse response, String name) {
    Header h = response.getFirstHeader(name);
    return h == null ? null : h.getValue();
  }
}
