package com.fairbuy.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import org.bouncycastle.crypto.generators.SCrypt;

/** Node-compatible scrypt password hashing: `scrypt:<saltHex>:<hashHex>` (N=16384, r=8, p=1, 64-byte key). */
public final class Scrypt {
  private Scrypt() {}

  private static final int N = 16384, R = 8, P = 1, DK_LEN = 64;
  private static final SecureRandom RANDOM = new SecureRandom();

  public static String hash(String password) {
    byte[] salt = new byte[16];
    RANDOM.nextBytes(salt);
    String saltHex = HexFormat.of().formatHex(salt);
    return hashWithSalt(password, saltHex);
  }

  public static String hashWithSalt(String password, String salt) {
    byte[] derived = SCrypt.generate(password.getBytes(StandardCharsets.UTF_8),
        salt.getBytes(StandardCharsets.UTF_8), N, R, P, DK_LEN);
    return "scrypt:" + salt + ":" + HexFormat.of().formatHex(derived);
  }

  public static boolean verify(String password, String encoded) {
    try {
      String[] parts = encoded.split(":");
      if (parts.length != 3 || !"scrypt".equals(parts[0])) return false;
      byte[] expected = HexFormat.of().parseHex(parts[2]);
      byte[] actual = SCrypt.generate(password.getBytes(StandardCharsets.UTF_8),
          parts[1].getBytes(StandardCharsets.UTF_8), N, R, P, DK_LEN);
      return MessageDigest.isEqual(actual, expected);
    } catch (Exception e) {
      return false;
    }
  }

  public static String sha256Hex(String value) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
