package com.xuewu.xards;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;

/**
 * 桌面端到端测试：用**和手机上同一份** Java 注入器，把官方 kards.apk 变成
 * 一份 RARDS APK（改清单 / 换名字 / 换图标 / 塞 dex / 重签），然后交给
 * apksigner / aapt2 检查。
 *
 * <pre>
 * javac -cp "build\javac;E:\Android\Sdk\build-tools\36.0.0\lib\apksigner.jar" \
 *       -d temp\inject-test tools\javatest\InjectTest.java
 * java -cp "temp\inject-test;build\javac;...\apksigner.jar" com.xuewu.xards.InjectTest
 * </pre>
 */
public final class InjectTest {

    public static void main(String[] args) throws Exception {
        File official = new File(args.length > 0 ? args[0] : "kards.apk");
        File self = new File(args.length > 1 ? args[1] : "out/RARDS-kmod-dev.apk");
        File out = new File(args.length > 2 ? args[2] : "temp/inject-test/RARDS-new.apk");
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new IllegalStateException("建不了目录: " + parent);
        }

        SigningKey key = SigningKey.load(
                read(new File("tools/keys/testkey.pk8")),
                read(new File("tools/keys/testkey.x509.pem")));
        System.out.println("key: selftest=" + key.selfTest() + " sha256=" + key.certSha256Hex());

        long started = System.currentTimeMillis();
        RardsInjector.Result result = RardsInjector.build(official, out, self, key,
                new RardsInjector.Progress() {
                    @Override
                    public void step(String text) {
                        System.out.println("  · " + text);
                    }
                });
        long ms = System.currentTimeMillis() - started;

        System.out.println("official : " + result.originalPackage
                + " " + result.versionName + " (" + result.versionCode + ")");
        System.out.println("dex      : " + result.dexName);
        System.out.println("icon     : " + (result.iconReplaced ? "换了" : "没换"));
        System.out.println("name     : " + (result.nameReplaced ? "换了" : "没换"));
        System.out.println("steps    : " + result.steps);
        System.out.println("apk      : " + out.getAbsolutePath() + "  (" + result.size + " B)");
        System.out.println("time     : " + ms + " ms");
    }

    private static byte[] read(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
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
}
