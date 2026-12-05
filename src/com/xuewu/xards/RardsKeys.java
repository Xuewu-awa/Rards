package com.xuewu.xards;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * 端内注入用的签名密钥（AOSP testkey）在 Android 侧的一点点胶水。
 *
 * <p>密钥本体在 {@code assets/sign/}：{@code testkey.pk8} 是 PKCS#8 私钥，
 * {@code testkey.x509.pem} 是证书。它本来就是 AOSP 公开的测试密钥，不是谁的私密身份；
 * 放在包里是「端内自更新」能成立的前提——新包必须和旧包同签名才能覆盖安装。
 *
 * <p>用之前先和当前安装包的签名比一下：对不上就拒绝注入（免得白下 1.2 GB、
 * 白注入一次，最后在安装那一步才失败）。
 */
final class RardsKeys {

    private static final String TAG = "RARDS.Sign";
    static final String PK8_ASSET = "sign/testkey.pk8";
    static final String CERT_ASSET = "sign/testkey.x509.pem";

    private RardsKeys() {
    }

    /** 从 assets 读密钥；读不到就是「这一版没有带钥匙」，端内更新不可用 */
    static SigningKey load(Context ctx) throws Exception {
        return SigningKey.load(readAsset(ctx, PK8_ASSET), readAsset(ctx, CERT_ASSET));
    }

    static boolean available(Context ctx) {
        try {
            readAsset(ctx, PK8_ASSET);
            readAsset(ctx, CERT_ASSET);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 当前装着的 APK 是不是这把钥匙签的。
     *
     * <p>只比第一张证书的 SHA-256：覆盖安装看的就是它，v2 / v3 的证书是同一张。
     */
    static boolean matchesInstalled(Context ctx, SigningKey key) {
        try {
            String installed = installedCertSha256(ctx);
            if (installed.isEmpty()) {
                return false;
            }
            return Arrays.equals(hexToBytes(installed), key.certSha256());
        } catch (Throwable t) {
            Log.w(TAG, "比对签名失败", t);
            return false;
        }
    }

    /** 当前 APK 签名证书的 SHA-256（给界面显示用，出错返回空串） */
    static String installedCertSha256(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo info = pm.getPackageInfo(ctx.getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            Signature[] sigs = info.signingInfo == null ? null
                    : info.signingInfo.getApkContentsSigners();
            if (sigs == null || sigs.length == 0) {
                return "";
            }
            byte[] d = MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray());
            return SigningKey.hex(d);
        } catch (Throwable t) {
            return "";
        }
    }

    private static byte[] readAsset(Context ctx, String name) throws IOException {
        InputStream in = ctx.getAssets().open(name);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private static byte[] hexToBytes(String hex) {
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
