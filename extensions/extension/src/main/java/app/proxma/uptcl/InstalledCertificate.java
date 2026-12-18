package app.proxma.uptcl;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds the certificate the app is actually signed with right now to a signature-pinning allow-list.
 *
 * <p>UPTCL's startup RASP hands its signature verifier a baked-in {@code String[]} of trusted
 * certificate SHA-256 hex digests. A re-signed build carries a different certificate, so the
 * verifier finds no match and the app aborts. This helper computes the SHA-256 of the currently
 * installed signing certificate(s) and appends them to a copy of that allow-list, so the running
 * certificate is treated as trusted by the app's own comparison — no need to know the original key
 * or to locate the comparison itself.
 *
 * <p>The method is side-effect free and never throws: on a null argument or any failure it returns
 * the original array unchanged, leaving the app's behaviour exactly as shipped.
 */
public final class InstalledCertificate {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private InstalledCertificate() {
    }

    /**
     * Returns {@code digests} with the SHA-256 (lowercase hex) of each installed signing
     * certificate appended. Returns {@code digests} untouched if it or {@code context} is null, if
     * no signing certificates can be read, or on any error.
     */
    public static String[] appendSha256Hex(Context context, String[] digests) {
        if (context == null || digests == null) {
            return digests;
        }
        try {
            Signature[] signers = signingCertificates(context);
            if (signers == null || signers.length == 0) {
                return digests;
            }

            List<String> combined = new ArrayList<>(digests.length + signers.length);
            for (String digest : digests) {
                combined.add(digest);
            }

            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            for (Signature signer : signers) {
                if (signer == null) {
                    continue;
                }
                String hex = toHex(sha256.digest(signer.toByteArray()));
                if (!combined.contains(hex)) {
                    combined.add(hex);
                }
            }

            return combined.toArray(new String[0]);
        } catch (Throwable t) {
            return digests;
        }
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signingCertificates(Context context) throws Exception {
        PackageManager pm = context.getPackageManager();
        String pkg = context.getPackageName();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo signingInfo = info.signingInfo;
            if (signingInfo == null) {
                return null;
            }
            return signingInfo.getApkContentsSigners();
        }

        PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
        return info.signatures;
    }

    private static String toHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            chars[i * 2] = HEX[value >>> 4];
            chars[i * 2 + 1] = HEX[value & 0x0F];
        }
        return new String(chars);
    }
}
