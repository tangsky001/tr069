package com.PilotACS.report;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 统计上报混合加密信封（rep:v1），与服务端 Tr069ReportCrypto.decrypt 对应：
 *
 *   rep:v1:&lt;keyId&gt;:&lt;wrappedKeyB64&gt;:&lt;ivB64&gt;:&lt;cipherB64&gt;
 *
 * - 随机 AES-256 密钥以 GCM（12 字节 IV、128 位 tag）加密完整上报 JSON；
 * - 该 AES 密钥再经内置 RSA 公钥 OAEP-SHA256（MGF1 同为 SHA-256）包裹，
 *   显式 OAEPParameterSpec 与服务端解密参数一致，避免 MGF1 默认 SHA-1 互解失败；
 * - keyId 为格式保留字段，服务端不校验，固定 "acs"。
 *
 */
public final class ReportEncryptor {


    private static final String ENVELOPE_PREFIX = "rep:v1:";
    private static final String KEY_ID = "acs";
    private static final String RSA_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
    private static final String AES_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int AES_KEY_BITS = 256;

    private static final SecureRandom RANDOM = new SecureRandom();

    private ReportEncryptor() {
    }

    /** 加密失败直接抛出，由调用边界放弃本次请求。 */
    public static String encrypt(String reportJson) throws Exception {
        return encrypt(reportJson, loadPublicKey(com.PilotACS.common.runtime.RuntimeBytes.reportKey()));
    }

    static String encrypt(String reportJson, PublicKey publicKey) throws Exception {

        // 随机 AES-256 密钥 + GCM 加密上报 JSON
        byte[] aesKeyBytes = new byte[AES_KEY_BITS / 8];
        RANDOM.nextBytes(aesKeyBytes);
        SecretKeySpec aesKey = new SecretKeySpec(aesKeyBytes, "AES");
        byte[] iv = new byte[GCM_IV_LEN];
        RANDOM.nextBytes(iv);
        Cipher aes = Cipher.getInstance(AES_TRANSFORMATION);
        aes.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] cipherText = aes.doFinal(reportJson.getBytes(StandardCharsets.UTF_8));

        // RSA-OAEP-SHA256（MGF1-SHA256）包裹 AES 密钥
        Cipher rsa = Cipher.getInstance(RSA_TRANSFORMATION);
        rsa.init(Cipher.ENCRYPT_MODE, publicKey, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] wrappedKey = rsa.doFinal(aesKeyBytes);

        Base64.Encoder encoder = Base64.getEncoder();
        return ENVELOPE_PREFIX + KEY_ID
                + ":" + encoder.encodeToString(wrappedKey)
                + ":" + encoder.encodeToString(iv)
                + ":" + encoder.encodeToString(cipherText);
    }

    /**
     * 载入公钥：兼容裸 Base64（X.509 SubjectPublicKeyInfo）与 PEM（-----BEGIN PUBLIC KEY-----）。
     */
    private static PublicKey loadPublicKey(String raw) throws Exception {
        String base64 = raw
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        byte[] der = Base64.getDecoder().decode(base64);
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
    }
}
