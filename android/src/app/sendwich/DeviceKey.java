package app.sendwich;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

final class DeviceKey {
    private static final String ALIAS = "sendwich-tls";
    final SSLContext tls;
    final String key;
    final KeyManager[] managers;
    final X509Certificate certificate;

    private static synchronized KeyStore load() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyPairGenerator gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(new X500Principal("CN=Sendwich"))
                    .setCertificateNotBefore(new Date(0L))
                    .setCertificateNotAfter(new Date(4102444800000L))
                    .build());
            gen.generateKeyPair();
        }
        return store;
    }

    DeviceKey() throws Exception {
        KeyStore store = load();
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, null);
        managers = factory.getKeyManagers();
        certificate = (X509Certificate) store.getCertificate(ALIAS);
        tls = SSLContext.getInstance("TLS");
        tls.init(managers, null, null);
        key = ShareServer.newKey(certificate);
    }
}
