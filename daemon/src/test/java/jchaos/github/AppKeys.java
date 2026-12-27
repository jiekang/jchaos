package jchaos.github;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import jchaos.config.PrivateFiles;

/** Test keys for the GitHub App classes, generated with {@link KeyPairGenerator} and written as PEM files. */
final class AppKeys {

    /** Bytes before the PKCS#1 key inside a PKCS#8 envelope of an RSA key with a 2-byte DER length. */
    private static final int PKCS8_PREFIX = 26;

    private AppKeys() {}

    static KeyPair rsa(int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static KeyPair ec() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(256);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String pkcs8Pem(KeyPair pair) {
        return pem("PRIVATE KEY", pair.getPrivate().getEncoded());
    }

    /** The PKCS#1 form that GitHub downloads: the content of the OCTET STRING inside the PKCS#8 envelope. */
    static String pkcs1Pem(KeyPair pair) {
        byte[] pkcs8 = pair.getPrivate().getEncoded();
        return pem("RSA PRIVATE KEY", Arrays.copyOfRange(pkcs8, PKCS8_PREFIX, pkcs8.length));
    }

    static String pem(String label, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + label + "-----\n" + body + "\n-----END " + label + "-----\n";
    }

    /** Writes {@code content} to {@code file} with mode 0600. */
    static Path write(Path file, String content) throws IOException {
        PrivateFiles.createFile(file);
        Files.writeString(file, content, StandardCharsets.US_ASCII);
        return file;
    }
}
