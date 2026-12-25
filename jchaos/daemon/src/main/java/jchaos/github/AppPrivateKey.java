package jchaos.github;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import jchaos.config.PrivateFiles;

/**
 * Loads the private key of the GitHub App from a PEM file. GitHub hands out PKCS#1 ({@code BEGIN RSA PRIVATE KEY}); a
 * PKCS#8 file ({@code BEGIN PRIVATE KEY}) is accepted as well. A PKCS#1 key is wrapped in a PKCS#8 envelope with a fixed
 * ASN.1 prefix, so no extra library is needed. The key must be an unencrypted RSA key of at least 2048 bits, in a file
 * that only its owner can access. Error messages name the file, never any key content.
 */
public final class AppPrivateKey {

    static final int MIN_BITS = 2048;

    private static final String PKCS8_BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String PKCS8_END = "-----END PRIVATE KEY-----";
    private static final String PKCS1_BEGIN = "-----BEGIN RSA PRIVATE KEY-----";
    private static final String PKCS1_END = "-----END RSA PRIVATE KEY-----";

    /** DER of {@code SEQUENCE { OID rsaEncryption, NULL }}, the AlgorithmIdentifier of an RSA PKCS#8 key. */
    private static final byte[] RSA_ALGORITHM = {
        0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00
    };

    private AppPrivateKey() {}

    /**
     * @throws InvalidAppKeyException when the file is missing, not private, encrypted, not RSA, too small or malformed
     */
    public static PrivateKey load(Path file) {
        String pem;
        try {
            if (!PrivateFiles.isPrivate(file)) {
                throw new InvalidAppKeyException("GitHub App private key file " + file
                        + " is accessible by group or others; restrict it to the owner (chmod 600)");
            }
            pem = Files.readString(file, StandardCharsets.US_ASCII);
        } catch (NoSuchFileException e) {
            throw new InvalidAppKeyException("GitHub App private key file " + file + " does not exist");
        } catch (IOException e) {
            throw new InvalidAppKeyException("GitHub App private key file " + file + " cannot be read");
        }
        return parse(pem, file);
    }

    private static PrivateKey parse(String pem, Path file) {
        String where = "GitHub App private key file " + file;
        if (pem.contains("ENCRYPTED")) {
            throw new InvalidAppKeyException(where + " is encrypted; the daemon needs an unencrypted key");
        }
        if (pem.contains("BEGIN EC PRIVATE KEY")) {
            throw new InvalidAppKeyException(where + " is not an RSA key (EC); GitHub Apps sign with RSA");
        }
        byte[] pkcs8;
        if (pem.contains(PKCS8_BEGIN)) {
            pkcs8 = decode(pem, PKCS8_BEGIN, PKCS8_END, where);
        } else if (pem.contains(PKCS1_BEGIN)) {
            pkcs8 = wrapPkcs1(decode(pem, PKCS1_BEGIN, PKCS1_END, where));
        } else {
            throw new InvalidAppKeyException(where + " is not a PEM RSA private key"
                    + " (expected BEGIN PRIVATE KEY or BEGIN RSA PRIVATE KEY)");
        }
        PrivateKey key;
        try {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (GeneralSecurityException e) {
            throw new InvalidAppKeyException(where + " is not an RSA private key (other key types are not supported)"
                    + " or is malformed");
        }
        if (!(key instanceof RSAPrivateKey rsa)) {
            throw new InvalidAppKeyException(where + " is not an RSA key");
        }
        int bits = rsa.getModulus().bitLength();
        if (bits < MIN_BITS) {
            throw new InvalidAppKeyException(where + " is a " + bits + "-bit RSA key; at least " + MIN_BITS
                    + " bits are required");
        }
        return key;
    }

    private static byte[] decode(String pem, String begin, String end, String where) {
        int from = pem.indexOf(begin) + begin.length();
        int to = pem.indexOf(end, from);
        if (to < 0) {
            throw new InvalidAppKeyException(where + " has no " + end + " line");
        }
        try {
            return Base64.getMimeDecoder().decode(pem.substring(from, to));
        } catch (IllegalArgumentException e) {
            throw new InvalidAppKeyException(where + " is not valid Base64");
        }
    }

    /** {@code SEQUENCE { INTEGER 0, AlgorithmIdentifier(rsaEncryption), OCTET STRING { pkcs1 } }}. */
    private static byte[] wrapPkcs1(byte[] pkcs1) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {0x02, 0x01, 0x00});
        body.writeBytes(RSA_ALGORITHM);
        body.write(0x04);
        writeLength(body, pkcs1.length);
        body.writeBytes(pkcs1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x30);
        writeLength(out, body.size());
        out.writeBytes(body.toByteArray());
        return out.toByteArray();
    }

    private static void writeLength(ByteArrayOutputStream out, int length) {
        if (length < 0x80) {
            out.write(length);
        } else if (length <= 0xff) {
            out.write(0x81);
            out.write(length);
        } else if (length <= 0xffff) {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length);
        } else {
            out.write(0x83);
            out.write(length >> 16);
            out.write(length >> 8);
            out.write(length);
        }
    }

    /** The key file is missing, loose, encrypted, not RSA, too small or malformed. The message names the file only. */
    public static class InvalidAppKeyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public InvalidAppKeyException(String message) {
            super(message);
        }
    }
}
