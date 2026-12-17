package com.devziyad.necesse;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** The saved Steam sign-in: a refresh token, encrypted with a key that never leaves the phone. */
final class SteamLogin {
    private static final String KEY = "steam-login";
    final String account, token;
    final long steamId;

    SteamLogin(String account, String token, long steamId) {
        this.account = account;
        this.token = token;
        this.steamId = steamId;
    }

    private static File file(Context c) { return new File(c.getFilesDir(), "steam-login"); }

    static boolean exists(Context c) { return file(c).isFile(); }

    static void delete(Context c) {
        file(c).delete();
        AppFiles.deleteRecursively(new File(c.getFilesDir(), "steam")); // the client's own cache
    }

    void save(Context c) throws IOException {
        try {
            byte[] plain = new JSONObject().put("account", account).put("token", token).put("steamid", steamId)
                    .toString().getBytes(StandardCharsets.UTF_8);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV(), sealed = cipher.doFinal(plain);
            byte[] out = new byte[1 + iv.length + sealed.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(sealed, 0, out, 1 + iv.length, sealed.length);
            Files.write(file(c).toPath(), out);
        } catch (GeneralSecurityException | JSONException e) {
            throw new IOException("Could not save the sign-in", e);
        }
    }

    static SteamLogin load(Context c) throws IOException {
        try {
            byte[] in = Files.readAllBytes(file(c).toPath());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, in, 1, in[0]));
            JSONObject o = new JSONObject(new String(
                    cipher.doFinal(Arrays.copyOfRange(in, 1 + in[0], in.length)), StandardCharsets.UTF_8));
            return new SteamLogin(o.getString("account"), o.getString("token"), o.getLong("steamid"));
        } catch (GeneralSecurityException | JSONException e) {
            throw new IOException("Could not read the saved sign-in; sign out and in again", e);
        }
    }

    private static SecretKey key() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(KEY, null);
        if (key != null) return key;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
