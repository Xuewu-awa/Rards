package com.xuewu.xards;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * 一把签名钥匙（私钥 + 证书），纯 Java，桌面和 Android 都能用。
 *
 * <p>端内注入必须用**和当前安装包同一把**钥匙：安卓只允许同签名覆盖安装，换钥匙
 * 就得卸载重装，模组 / pak / 存档全丢。RARDS 用的是 AOSP 的公开 testkey
 * （{@code tools/keys/testkey.pk8}），它跟着 APK 走，放在 {@code assets/sign/}。
 *
 * <p>这个类不碰 Android API，{@link RardsKeys} 负责从 assets 读、和当前安装包比对。
 */
final class SigningKey {

    final PrivateKey key;
    final X509Certificate cert;

    private SigningKey(PrivateKey key, X509Certificate cert) {
        this.key = key;
        this.cert = cert;
    }

    /** PKCS#8 DER 私钥 + X.509 证书（DER 或 PEM 都行） */
    static SigningKey load(byte[] pk8, byte[] certBytes) throws Exception {
        PrivateKey key = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(pk8));
        ByteArrayOutputStream der = new ByteArrayOutputStream();
        byte[] certDer = pemToDer(certBytes);
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(certDer));
        return new SigningKey(key, cert);
    }

    /** 签一段数据再验，确认私钥和证书是一对 */
    boolean selfTest() {
        try {
            byte[] probe = "rards-signing-selftest".getBytes("UTF-8");
            Signature sign = Signature.getInstance("SHA256withRSA");
            sign.initSign(key);
            sign.update(probe);
            byte[] sig = sign.sign();
            Signature verify = Signature.getInstance("SHA256withRSA");
            verify.initVerify(cert.getPublicKey());
            verify.update(probe);
            return verify.verify(sig);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 证书 DER 的 SHA-256（和 PackageManager 给的签名字节比的是这个） */
    byte[] certSha256() {
        try {
            return MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    String certSha256Hex() {
        return hex(certSha256());
    }

    // ==================== 小工具 ====================

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /** PEM（-----BEGIN CERTIFICATE-----）→ DER；已经是 DER 就原样返回 */
    static byte[] pemToDer(byte[] raw) throws IOException {
        String text = new String(raw, "UTF-8");
        if (text.indexOf("-----BEGIN") < 0) {
            return raw;
        }
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\r?\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("-----")) {
                continue;
            }
            body.append(s);
        }
        return Base64.getDecoder().decode(body.toString());
    }
}
