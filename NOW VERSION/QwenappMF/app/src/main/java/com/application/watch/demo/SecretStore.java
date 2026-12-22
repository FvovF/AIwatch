package com.application.watch.demo;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Stores the API key outside the ordinary preferences file. */
public final class SecretStore {
    private static final String PREFS = "secrets";
    private static final String KEY_ALIAS = "aiwatch_api_key";
    private static final String CIPHER = "api_key_ciphertext";
    private static final String IV = "api_key_iv";

    private SecretStore() {
    }

    public static synchronized String getApiKey(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences secure = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String encrypted = secure.getString(CIPHER, "");
        if (!encrypted.isEmpty() && Build.VERSION.SDK_INT >= 23) {
            try {
                String value = decrypt(encrypted, secure.getString(IV, ""));
                if (value != null) return value;
            } catch (Throwable ignored) {
                // A restored preference without its device keystore key is unusable.
                secure.edit().remove(CIPHER).remove(IV).apply();
            }
        }
        String legacySecure = secure.getString("plain_api_key", "");
        if (!legacySecure.isEmpty()) return legacySecure;

        // One-time migration from the old plain SharedPreferences value.
        SharedPreferences legacy = app.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        String old = legacy.getString("api_key", "");
        if (!old.isEmpty()) {
            if (storeApiKey(app, old)) {
                legacy.edit().remove("api_key").commit();
                return old;
            }
        }
        return "";
    }

    public static synchronized void setApiKey(Context context, String value) {
        storeApiKey(context, value);
    }

    private static boolean storeApiKey(Context context, String value) {
        Context app = context.getApplicationContext();
        String key = value == null ? "" : value.trim();
        SharedPreferences secure = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (key.isEmpty()) {
            boolean ok = secure.edit().remove(CIPHER).remove(IV).remove("plain_api_key").commit();
            app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().remove("api_key").commit();
            return ok;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                // Android Keystore requires randomized encryption. Let the
                // provider create the IV and persist the exact value used.
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
                byte[] encrypted = cipher.doFinal(key.getBytes(StandardCharsets.UTF_8));
                boolean ok = secure.edit()
                        .putString(CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                        .putString(IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                        .remove("plain_api_key")
                        .commit();
                if (!ok) return false;
                app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().remove("api_key").commit();
                return true;
            } catch (Throwable ignored) {
                // Fall through to the legacy fallback on a broken vendor keystore.
            }
        }
        // Android 21–22 has no AES key generator in AndroidKeyStore. Keep the
        // value in a separate preference file so it can still be excluded from backup.
        boolean ok = secure.edit().remove(CIPHER).remove(IV).putString("plain_api_key", key).commit();
        if (ok) app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().remove("api_key").commit();
        return ok;
    }

    @TargetApi(23)
    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) store.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    @TargetApi(23)
    private static String decrypt(String encoded, String encodedIv) throws Exception {
        byte[] data = Base64.decode(encoded, Base64.DEFAULT);
        byte[] iv = Base64.decode(encodedIv, Base64.DEFAULT);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }
}
