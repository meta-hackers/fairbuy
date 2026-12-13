package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.fairbuy.core.Evidence;
import com.fairbuy.core.Field;
import com.fairbuy.core.FinalPrice;
import com.fairbuy.core.Offer;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.images.ImageProxyService;
import com.fairbuy.images.Links;
import com.fairbuy.images.OfferVerification;
import com.fairbuy.images.ProductImages;
import com.fairbuy.images.PublicNetwork;
import org.junit.jupiter.api.Test;

class ImagesTest {

  @Test
  void safeUrlsRejectPrivateAndNonHttps() {
    assertEquals("https://images.shop-cdn.org/a.jpg", Links.safeUrl("https://images.shop-cdn.org/a.jpg"));
    assertEquals("https://shop.example.ch/p?x=1", Links.safeUrl("https://SHOP.example.ch./p?x=1#frag"));
    for (String bad : new String[]{
        "http://images.shop-cdn.org/a.jpg", "https://user:pass@images.shop-cdn.org/a.jpg",
        "https://images.shop-cdn.org:8443/a.jpg", "https://127.0.0.1/a.jpg",
        "https://[::1]/a.jpg", "https://localhost/a.jpg", "https://foo.local/a.jpg",
        "https://example.com/a.jpg", "https://sub.example.com/a.jpg", "not a url", ""}) {
      assertNull(Links.safeUrl(bad), bad);
    }
    assertEquals("https://images.shop-cdn.org/a.jpg", Links.safeUrl("https://images.shop-cdn.org:443/a.jpg"));
  }

  @Test
  void safeImageUrlAcceptsSameSiteAndKnownCdns() {
    List<String> sources = List.of("https://www.galaxus.ch/en/product/1");
    assertEquals("https://www.galaxus.ch/img/a.jpg", Links.safeImageUrl("https://www.galaxus.ch/img/a.jpg", sources));
    assertEquals("https://media-amazon.com/a.jpg", Links.safeImageUrl("https://media-amazon.com/a.jpg", sources));
    assertEquals("https://galaxus.com/a.jpg", Links.safeImageUrl("https://galaxus.com/a.jpg", sources));
    assertNull(Links.safeImageUrl("https://unrelated-shop.org/a.jpg", sources));
    assertNull(Links.safeImageUrl("http://www.galaxus.ch/a.jpg", sources));
    assertNull(Links.safeImageUrl(null, sources));
  }

  @Test
  void siteKeyHandlesMultiPartSuffixes() {
    assertEquals("galaxus.ch", Links.siteKey("www.galaxus.ch"));
    assertEquals("shop.co.uk", Links.siteKey("www.shop.co.uk"));
    assertEquals("example.com", Links.siteKey("example.com"));
  }

  @Test
  void publicIpv4RangesRejected() {
    for (String bad : new String[]{"10.0.0.1", "127.0.0.1", "192.168.1.1", "172.16.0.1", "172.31.255.1",
        "169.254.1.1", "100.64.0.1", "100.127.0.1", "0.0.0.0", "198.18.0.1", "198.51.100.1", "203.0.113.1",
        "224.0.0.1", "255.255.255.255", "192.0.0.1", "::1", "999.1.1.1"}) {
      assertFalse(PublicNetwork.isPublicIpv4(bad), bad);
    }
    for (String ok : new String[]{"8.8.8.8", "172.32.0.1", "192.169.1.1", "93.184.216.34"}) {
      assertTrue(PublicNetwork.isPublicIpv4(ok), ok);
    }
  }

  private static Offer baseOffer() {
    Offer o = new Offer();
    o.schemaVersion = 1;
    o.id = "o1";
    o.category = "laptop";
    o.mode = "live";
    o.provenanceUrl = "https://shop.example.org/item";
    o.fetchedAt = "2026-01-01T00:00:00Z";
    o.availability = "available";
    o.title = "Widget";
    o.seller = "Shop";
    Evidence ev = new Evidence("url", o.provenanceUrl, "quote", "2026-01-01T00:00:00Z");
    o.condition = Field.sellerClaim("new", List.of(ev));
    o.price = new FinalPrice("EUR", 69857L);
    o.evidence = List.of(ev);
    return o;
  }

  @Test
  void parsePageAmountFormats() {
    assertEquals(69857.0, OfferVerification.parsePageAmount("69857"));
    assertEquals(69857.0, OfferVerification.parsePageAmount("69857.00"));
    assertEquals(69857.0, OfferVerification.parsePageAmount("69.857"));
    assertEquals(1299.9, OfferVerification.parsePageAmount("1.299,90"));
    assertNull(OfferVerification.parsePageAmount("abc"));
  }

  @Test
  void pagePriceEvidenceReadsStructuredData() {
    String html = "<html><head><script type=\"application/ld+json\">"
        + "{\"@type\":\"Product\",\"offers\":{\"@type\":\"Offer\",\"price\":\"698.57\",\"priceCurrency\":\"EUR\",\"availability\":\"https://schema.org/InStock\"}}"
        + "</script><meta property=\"og:title\" content=\"Widget\">"
        + "</head><body>Widget EUR 698.57 in stock</body></html>";
    var evidence = OfferVerification.pagePriceEvidence(html);
    assertEquals(1, evidence.prices().size());
    assertEquals(698.57, evidence.prices().get(0).amount());
    assertEquals("EUR", evidence.prices().get(0).currency());
    assertEquals("available", evidence.availability());
    assertTrue(evidence.text().contains("EUR 698.57"));
  }

  @Test
  void applyPageEvidenceOutcomes() {
    Offer offer = baseOffer();

    // Unreadable page: price stays but unconfirmed, stock unknown.
    var unreadable = OfferVerification.applyPageEvidence(offer, null);
    assertEquals("unconfirmed", unreadable.offer().priceSource);
    assertEquals("unconfirmed", unreadable.outcome());
    assertEquals(69857L, unreadable.offer().price.amountCents);
    assertEquals("unknown", unreadable.offer().availability);
    assertTrue(unreadable.offer().missing.contains(OfferVerification.UNCONFIRMED_PRICE));
    assertTrue(unreadable.offer().missing.contains("Availability"));

    // Readable page that does not show the price: price dropped.
    var emptyPage = new OfferVerification.PageEvidence(List.of(), null, "Nothing about prices here");
    var dropped = OfferVerification.applyPageEvidence(offer, emptyPage);
    assertNull(dropped.offer().price.amountCents);
    assertEquals("unconfirmed", dropped.outcome());

    // Structured single different price replaces the extracted one.
    var structured = new OfferVerification.PageEvidence(
        List.of(new OfferVerification.PagePrice(650.0, "EUR")), "available", "Widget");
    var corrected = OfferVerification.applyPageEvidence(offer, structured);
    assertEquals(65000L, corrected.offer().price.amountCents);
    assertEquals("corrected", corrected.outcome());
    assertEquals("seller_page", corrected.offer().priceSource);

    // Ambiguous multiple structured prices never correct.
    var ambiguous = new OfferVerification.PageEvidence(List.of(
        new OfferVerification.PagePrice(650.0, "EUR"), new OfferVerification.PagePrice(700.0, "EUR")), "available", "Widget");
    var amb = OfferVerification.applyPageEvidence(offer, ambiguous);
    assertEquals("unconfirmed", amb.outcome());
    assertNull(amb.offer().price.amountCents);

    // Visible text next to currency confirms.
    var visible = new OfferVerification.PageEvidence(List.of(), "sold_out", "Only EUR 698.57 today");
    var confirmed = OfferVerification.applyPageEvidence(offer, visible);
    assertEquals("confirmed", confirmed.outcome());
    assertEquals("sold_out", confirmed.offer().availability);
  }

  @Test
  void textShowsPriceOnlyNextToCurrency() {
    assertTrue(OfferVerification.textShowsPrice("Price: EUR 698.57", 698.57, "EUR"));
    assertTrue(OfferVerification.textShowsPrice("698,57 \u20ac", 698.57, "EUR"));
    assertFalse(OfferVerification.textShowsPrice("Model 69857 units sold", 698.57, "EUR"));
    assertFalse(OfferVerification.textShowsPrice("EUR 698.58", 698.57, "EUR"));
  }

  @Test
  void sellerImagesPrefersJsonLdAndSkipsLogos() {
    String html = """
        <html><head>
        <script type="application/ld+json">{"@context":"https://schema.org","@type":"Product","image":"https://www.galaxus.ch/img/main.jpg"}</script>
        <link rel="image_src" href="https://www.galaxus.ch/img/link.jpg">
        <meta property="og:image" content="https://www.galaxus.ch/img/og.jpg">
        <meta property="og:image" content="https://www.galaxus.ch/img/logo.png">
        </head><body>
        <img itemprop="image" src="https://www.galaxus.ch/img/item.jpg">
        </body></html>""";
    var images = ProductImages.sellerImages(html, "https://www.galaxus.ch/en/product/1");
    assertTrue(images.contains("https://www.galaxus.ch/img/main.jpg"), images.toString());
    assertEquals("https://www.galaxus.ch/img/main.jpg", images.get(0));
    assertFalse(images.contains("https://www.galaxus.ch/img/logo.png"));
    assertTrue(ProductImages.isGenericImageUrl("https://www.galaxus.ch/img/logo-large.png"));
    assertFalse(ProductImages.isGenericImageUrl("https://www.galaxus.ch/img/main.jpg"));
  }

  @Test
  void imageProxyRejectsUnsafeTargetsWithoutFetching() {
    var proxy = new ImageProxyService((url, headers, maxBytes, timeout) -> {
      throw new AssertionError("fetcher must not be called for unsafe URL " + url);
    });
    assertNull(proxy.getPublicImage("http://images.shop-cdn.org/a.jpg", null, null));
    assertNull(proxy.getPublicImage("https://127.0.0.1/a.jpg", null, null));
    assertNull(proxy.getPublicImage("not-a-url", null, null));
  }

  @Test
  void imageProxyServesValidatedBytesAndCaches() throws Exception {
    byte[] png = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 1, 2, 3};
    var proxy = new ImageProxyService((url, headers, maxBytes, timeout) ->
        new com.fairbuy.images.PinnedFetcher.Response(200, null, "image/png", png.length, png, false));
    var first = proxy.getPublicImage("https://images.shop-cdn.org/a.png", null, null);
    assertNotNull(first);
    assertArrayEquals(png, first.body());
    var second = proxy.getPublicImage("https://images.shop-cdn.org/a.png", null, null);
    assertSame(first.body(), second.body());
    assertEquals(1, proxy.cacheSize());
  }

  @Test
  void imageProxyRejectsFakeRasterAndFallsBackOn403() {
    // HTML body claiming PNG is rejected by signature check.
    byte[] htmlBytes = "<html>blocked</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var fake = new ImageProxyService((url, headers, maxBytes, timeout) ->
        new com.fairbuy.images.PinnedFetcher.Response(200, null, "image/png", htmlBytes.length, htmlBytes, false));
    assertNull(fake.getPublicImage("https://images.shop-cdn.org/a.png", null, null));

    // 403 from origin -> wsrv fallback succeeds with a real (tiny) WebP signature.
    byte[] webp = "RIFFxxxxWEBP".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    var proxy = new ImageProxyService((url, headers, maxBytes, timeout) -> {
      if (url.startsWith("https://wsrv.nl/")) {
        return new com.fairbuy.images.PinnedFetcher.Response(200, null, "image/webp", webp.length, webp, false);
      }
      return new com.fairbuy.images.PinnedFetcher.Response(403, null, "text/html", 0, new byte[0], false);
    });
    var image = proxy.getPublicImage("https://images.shop-cdn.org/blocked.png?token=x", null, null);
    assertNotNull(image);
    assertEquals("image/webp", image.contentType());
    // disabled fallback -> null.
    proxy.configure("disabled");
    assertNull(proxy.getPublicImage("https://images.shop-cdn.org/blocked2.png", null, null));
  }

  @Test
  void rasterSignatureChecks() {
    // Exercised indirectly above; ensure JSON round-trip of Offer keeps fields intact.
    Offer o = baseOffer();
    String json = JsonUtils.write(o);
    Offer back = JsonUtils.read(json, Offer.class);
    assertEquals("o1", back.id);
    assertEquals(69857L, back.price.amountCents);
    assertTrue(back.condition instanceof Field.SellerClaim);
    assertEquals(Set.of("EUR"), Set.of(back.price.currency));
  }
}
