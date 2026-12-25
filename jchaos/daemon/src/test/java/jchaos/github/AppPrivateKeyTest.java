package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateKey;
import jchaos.github.AppPrivateKey.InvalidAppKeyException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AppPrivateKeyTest {

    @TempDir
    Path dir;

    @Test
    void loadsPkcs8() throws Exception {
        KeyPair pair = AppKeys.rsa(2048);
        Path file = AppKeys.write(dir.resolve("key.pem"), AppKeys.pkcs8Pem(pair));

        PrivateKey key = AppPrivateKey.load(file);

        assertThat(key.getEncoded()).isEqualTo(pair.getPrivate().getEncoded());
    }

    @Test
    void loadsPkcs1AsGitHubDownloadsIt() throws Exception {
        KeyPair pair = AppKeys.rsa(2048);
        String pem = AppKeys.pkcs1Pem(pair);
        assertThat(pem).startsWith("-----BEGIN RSA PRIVATE KEY-----");
        Path file = AppKeys.write(dir.resolve("key.pem"), pem);

        PrivateKey key = AppPrivateKey.load(file);

        assertThat(key).isInstanceOf(RSAPrivateKey.class);
        assertThat(((RSAPrivateKey) key).getPrivateExponent())
                .isEqualTo(((RSAPrivateKey) pair.getPrivate()).getPrivateExponent());
    }

    @Test
    void rejectsEncryptedPkcs8() throws Exception {
        Path file = AppKeys.write(dir.resolve("key.pem"), AppKeys.pem("ENCRYPTED PRIVATE KEY", new byte[64]));

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("encrypted");
    }

    @Test
    void rejectsEncryptedPkcs1() throws Exception {
        String pem = "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,00\n\nAAAA\n"
                + "-----END RSA PRIVATE KEY-----\n";
        Path file = AppKeys.write(dir.resolve("key.pem"), pem);

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("encrypted");
    }

    @Test
    void rejectsEcKeyInPkcs8() throws Exception {
        Path file = AppKeys.write(dir.resolve("key.pem"), AppKeys.pkcs8Pem(AppKeys.ec()));

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("not an RSA");
    }

    @Test
    void rejectsEcKeyInSec1Pem() throws Exception {
        Path file = AppKeys.write(dir.resolve("key.pem"), AppKeys.pem("EC PRIVATE KEY", new byte[32]));

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("not an RSA");
    }

    @Test
    void rejectsKeyUnder2048Bits() throws Exception {
        Path file = AppKeys.write(dir.resolve("key.pem"), AppKeys.pkcs1Pem(AppKeys.rsa(1024)));

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("1024-bit")
                .hasMessageContaining("2048");
    }

    @Test
    void rejectsMissingFile() {
        Path file = dir.resolve("missing.pem");

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    void rejectsLoosePermissions() throws Exception {
        Path file = AppKeys.write(dir.resolve("key.pem"), AppKeys.pkcs8Pem(AppKeys.rsa(2048)));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageContaining("group or others");
    }

    @Test
    void rejectsNonPemContentWithoutEchoingIt() throws Exception {
        Path file = AppKeys.write(dir.resolve("key.pem"), "hunter2-not-a-key");

        assertThatThrownBy(() -> AppPrivateKey.load(file))
                .isInstanceOf(InvalidAppKeyException.class)
                .hasMessageNotContaining("hunter2");
    }
}
