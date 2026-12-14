package com.rental.auth.workload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import org.springframework.security.converter.RsaKeyConverters;

record WorkloadSigningKeys(RSAKey activeKey, JWKSet publicKeys) {
    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    static WorkloadSigningKeys load(WorkloadProperties.Signing signing) {
        try {
            RSAKey activePublic = publicKey(signing.activeKid(), signing.publicKeyPath());
            RSAPrivateKey privateKey;
            try (var pem = Files.newInputStream(Path.of(signing.privateKeyPath()))) {
                privateKey = RsaKeyConverters.pkcs8().convert(pem);
            }
            RSAPublicKey publicKey = activePublic.toRSAPublicKey();
            if (!(privateKey instanceof RSAPrivateCrtKey crtKey)
                    || !publicKey.getModulus().equals(crtKey.getModulus())
                    || !publicKey.getPublicExponent().equals(crtKey.getPublicExponent())) {
                throw new IllegalArgumentException("The active RSA key pair does not match");
            }

            var published = new LinkedHashMap<String, RSAKey>();
            published.put(activePublic.getKeyID(), activePublic);
            String rotation = signing.rotationPublicKeys();
            if (rotation != null && !rotation.isBlank()) {
                for (String entry : rotation.split(",", -1)) {
                    String[] pair = entry.split("=", 2);
                    if (pair.length != 2 || published.containsKey(pair[0].strip())) {
                        throw new IllegalArgumentException("Duplicate or malformed workload rotation key");
                    }
                    RSAKey key = publicKey(pair[0].strip(), pair[1].strip());
                    published.put(key.getKeyID(), key);
                }
            }
            return new WorkloadSigningKeys(new RSAKey.Builder(activePublic).privateKey(privateKey).build(),
                    new JWKSet(List.copyOf(published.values())));
        } catch (IOException | JOSEException | RuntimeException ex) {
            // Converter and filesystem errors may include secret material or local paths.
            throw new IllegalStateException("Check workload signing key IDs, RSA PEM files and rotation configuration");
        }
    }

    @Override
    public String toString() {
        return "WorkloadSigningKeys[activeKid=" + activeKey.getKeyID() + "]";
    }

    private static RSAKey publicKey(String kid, String path) throws IOException {
        if (kid == null || !KEY_ID.matcher(kid).matches()) {
            throw new IllegalArgumentException("Invalid workload key ID");
        }
        try (var pem = Files.newInputStream(Path.of(path))) {
            RSAPublicKey key = RsaKeyConverters.x509().convert(pem);
            if (key.getModulus().bitLength() < 2048) {
                throw new IllegalArgumentException("Workload RSA keys must have at least 2048 bits");
            }
            return new RSAKey.Builder(key).keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();
        }
    }
}
