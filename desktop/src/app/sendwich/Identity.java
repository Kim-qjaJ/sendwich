package app.sendwich;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

record Identity(SSLContext tls, Certificate certificate) {
    static String random() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Generate one ephemeral identity per launch with the bundled JRE's own keytool. */
    static Identity create() throws IOException {
        String toolName = File.separatorChar == '\\' ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", toolName);
        if (!Files.isRegularFile(keytool)) throw new IOException("keytool이 포함된 Java 17 이상이 필요합니다.");
        Path tmp = Files.createTempDirectory("sendwich-");
        Path file = tmp.resolve("device.p12");
        try {
            String pass = random();
            ProcessBuilder builder = new ProcessBuilder(keytool.toString(),
                "-genkeypair", "-alias", "sendwich", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=Sendwich", "-validity", "3650", "-storetype", "PKCS12",
                "-keystore", file.toString(), "-storepass:env", "SENDWICH_KEY_PASS", "-noprompt");
            builder.environment().put("SENDWICH_KEY_PASS", pass);
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process process = builder.start();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
                    throw new IOException("기기 인증서를 만들지 못했습니다. 실행 환경과 임시 폴더를 확인하세요.");
            } finally {
                process.destroy();
            }
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(file)) { store.load(in, pass.toCharArray()); }
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, pass.toCharArray());
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(managers.getKeyManagers(), null, null);
            return new Identity(tls, store.getCertificate("sendwich"));
        } catch (GeneralSecurityException | InterruptedException e) {
            throw new IOException("기기 인증서를 초기화할 수 없습니다.", e);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(tmp);
        }
    }
}
