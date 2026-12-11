package jp.kinako.house;

import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Zero-dependency E2EE helper (RFC 8439 ChaCha20 + HMAC-SHA256 Encrypt-then-MAC + GZIP).
 * Wire format (Base64 NO_WRAP):
 *   [1 byte version=2][12 bytes nonce][ciphertext...][32 bytes HMAC-SHA256(K_mac, version||nonce||ciphertext)]
 * Keys: PBKDF2-HMAC-SHA256(secret, "park-v2-kdf", 210k) master key,
 * per-purpose sub-keys via HMAC(master, "park-v2-<purpose>").
 *
 * Compatible bit-for-bit with bridge/house_browser.py (pure Python 3 stdlib).
 */
public final class BridgeCrypto {

    private static final byte VERSION = 2;
    private static final SecureRandom RNG = new SecureRandom();

    /** Hard cap on decompressed payload size (zip-bomb / OOM guard). */
    private static final int MAX_GUNZIP_BYTES = 512 * 1024;

    private BridgeCrypto() {}

    private static final java.util.Map<String, byte[]> MASTER_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static byte[] masterKey(String secret) throws Exception {
        byte[] cached = MASTER_CACHE.get(secret);
        if (cached != null) return cached;
        byte[] derived = pbkdf2(secret.getBytes(StandardCharsets.UTF_8),
                "park-v2-kdf".getBytes(StandardCharsets.UTF_8), 210_000, 32);
        MASTER_CACHE.put(secret, derived);
        return derived;
    }

    private static byte[] subKey(String secret, String purpose) throws Exception {
        return hmacSha256(masterKey(secret),
                ("park-v2-" + purpose).getBytes(StandardCharsets.UTF_8));
    }

    /** PBKDF2-HMAC-SHA256 with explicit UTF-8 password bytes
     *  (PBEKeySpec would mangle non-ASCII passphrases). */
    private static byte[] pbkdf2(byte[] password, byte[] salt,
                                 int iterations, int dkLen) throws Exception {
        byte[] out = new byte[dkLen];
        int blocks = (dkLen + 31) / 32;
        for (int block = 1; block <= blocks; block++) {
            byte[] msg = new byte[salt.length + 4];
            System.arraycopy(salt, 0, msg, 0, salt.length);
            msg[salt.length + 3] = (byte) block;
            byte[] u = hmacSha256(password, msg);
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = hmacSha256(password, u);
                for (int j = 0; j < 32; j++) t[j] ^= u[j];
            }
            int copy = Math.min(32, dkLen - (block - 1) * 32);
            System.arraycopy(t, 0, out, (block - 1) * 32, copy);
        }
        return out;
    }

    public static String deriveTopic(String secret, String direction, int tabIndex) throws Exception {
        byte[] hash = subKey(secret, "topic-" + direction + "-tab" + tabIndex);
        StringBuilder sb = new StringBuilder("house-");
        sb.append(direction).append('-');
        for (int i = 0; i < 12; i++) {
            sb.append(String.format("%02x", hash[i] & 0xFF));
        }
        return sb.toString();
    }

    public static String encryptJson(String secret, String jsonText) throws Exception {
        byte[] plain = gzip(jsonText.getBytes(StandardCharsets.UTF_8));
        byte[] encKey = subKey(secret, "enc");
        byte[] macKey = subKey(secret, "mac");

        byte[] nonce = new byte[12];
        RNG.nextBytes(nonce);

        byte[] cipher = chacha20Xor(encKey, nonce, 1, plain);

        byte[] body = new byte[1 + 12 + cipher.length];
        body[0] = VERSION;
        System.arraycopy(nonce, 0, body, 1, 12);
        System.arraycopy(cipher, 0, body, 13, cipher.length);

        byte[] tag = hmacSha256(macKey, body);
        byte[] out = new byte[body.length + tag.length];
        System.arraycopy(body, 0, out, 0, body.length);
        System.arraycopy(tag, 0, out, body.length, tag.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    public static String decryptJson(String secret, String b64) throws Exception {
        byte[] raw = Base64.decode(b64.trim(), Base64.DEFAULT);
        if (raw.length < 1 + 12 + 32) {
            throw new IllegalArgumentException("payload too short");
        }
        if (raw[0] != VERSION) {
            throw new IllegalArgumentException("unsupported version");
        }
        int bodyLen = raw.length - 32;
        byte[] body = new byte[bodyLen];
        byte[] givenTag = new byte[32];
        System.arraycopy(raw, 0, body, 0, bodyLen);
        System.arraycopy(raw, bodyLen, givenTag, 0, 32);

        byte[] macKey = subKey(secret, "mac");
        byte[] expectedTag = hmacSha256(macKey, body);
        if (!MessageDigest.isEqual(givenTag, expectedTag)) {
            throw new SecurityException("MAC verification failed");
        }

        byte[] nonce = new byte[12];
        System.arraycopy(body, 1, nonce, 0, 12);
        byte[] cipher = new byte[bodyLen - 13];
        System.arraycopy(body, 13, cipher, 0, cipher.length);

        byte[] encKey = subKey(secret, "enc");
        byte[] gz = chacha20Xor(encKey, nonce, 1, cipher);
        return new String(gunzip(gz), StandardCharsets.UTF_8);
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
            gos.write(data);
        }
        return bos.toByteArray();
    }

    private static byte[] gunzip(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] buf = new byte[2048];
            int n;
            while ((n = gis.read(buf)) != -1) {
                if (bos.size() + n > MAX_GUNZIP_BYTES) {
                    throw new IllegalArgumentException("decompressed payload too large");
                }
                bos.write(buf, 0, n);
            }
        }
        return bos.toByteArray();
    }

    // RFC 8439 ChaCha20 stream cipher
    private static byte[] chacha20Xor(byte[] key, byte[] nonce, int initialCounter, byte[] input) {
        int[] state = new int[16];
        state[0] = 0x61707865;
        state[1] = 0x3320646e;
        state[2] = 0x79622d32;
        state[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) {
            state[4 + i] = le32(key, i * 4);
        }
        state[13] = le32(nonce, 0);
        state[14] = le32(nonce, 4);
        state[15] = le32(nonce, 8);

        byte[] out = new byte[input.length];
        byte[] block = new byte[64];
        int counter = initialCounter;
        for (int offset = 0; offset < input.length; offset += 64) {
            state[12] = counter++;
            chachaBlock(state, block);
            int len = Math.min(64, input.length - offset);
            for (int i = 0; i < len; i++) {
                out[offset + i] = (byte) (input[offset + i] ^ block[i]);
            }
        }
        return out;
    }

    private static void chachaBlock(int[] in, byte[] out) {
        int[] x = new int[16];
        System.arraycopy(in, 0, x, 0, 16);
        for (int i = 0; i < 10; i++) {
            qr(x, 0, 4, 8, 12);
            qr(x, 1, 5, 9, 13);
            qr(x, 2, 6, 10, 14);
            qr(x, 3, 7, 11, 15);
            qr(x, 0, 5, 10, 15);
            qr(x, 1, 6, 11, 12);
            qr(x, 2, 7, 8, 13);
            qr(x, 3, 4, 9, 14);
        }
        for (int i = 0; i < 16; i++) {
            int v = x[i] + in[i];
            out[i * 4] = (byte) (v & 0xFF);
            out[i * 4 + 1] = (byte) ((v >>> 8) & 0xFF);
            out[i * 4 + 2] = (byte) ((v >>> 16) & 0xFF);
            out[i * 4 + 3] = (byte) ((v >>> 24) & 0xFF);
        }
    }

    private static void qr(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] ^ x[c], 7);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }
}
