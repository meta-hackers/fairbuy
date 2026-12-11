package com.fairbuy.images;

/** Only public IPv4 destinations are allowed for server-side page/image fetches (port of public-network.ts). */
public final class PublicNetwork {
  private PublicNetwork() {}

  public static boolean isPublicIpv4(String address) {
    String[] parts = address.split("\\.");
    if (parts.length != 4) return false;
    int[] octets = new int[4];
    for (int i = 0; i < 4; i++) {
      try {
        octets[i] = Integer.parseInt(parts[i]);
      } catch (NumberFormatException e) {
        return false;
      }
      if (octets[i] < 0 || octets[i] > 255) return false;
    }
    int a = octets[0], b = octets[1];
    return !(a == 0 || a == 10 || a == 127 || a >= 224
        || (a == 100 && b >= 64 && b <= 127) || (a == 169 && b == 254)
        || (a == 172 && b >= 16 && b <= 31) || (a == 192 && (b == 0 || b == 168))
        || (a == 198 && (b == 18 || b == 19 || b == 51)) || (a == 203 && b == 0));
  }
}
