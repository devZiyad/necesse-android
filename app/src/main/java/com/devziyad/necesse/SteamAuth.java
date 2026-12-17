package com.devziyad.necesse;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.spec.RSAPublicKeySpec;

import javax.crypto.Cipher;

/** Valve's sign-in service (IAuthenticationService), as a Steam client. */
final class SteamAuth {
    private static final String BASE = "https://api.steampowered.com/IAuthenticationService/";
    private static final int STEAM_CLIENT = 1; // EAuthTokenPlatformType
    static final int EMAIL_CODE = 2, DEVICE_CODE = 3, APP_APPROVAL = 4;

    private String clientId, requestId, steamId;
    private boolean approval;
    private int codeType;

    /** Sends the password, RSA-encrypted as Valve requires, and opens a sign-in session. */
    static SteamAuth begin(String account, String password) throws IOException {
        try {
            JSONObject key = call("GetPasswordRSAPublicKey", false, new JSONObject().put("account_name", account));
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
                    new BigInteger(key.getString("publickey_mod"), 16),
                    new BigInteger(key.getString("publickey_exp"), 16))));
            String encrypted = Base64.encodeToString(
                    cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
            JSONObject device = new JSONObject().put("device_friendly_name", "Necesse on Android")
                    .put("platform_type", STEAM_CLIENT);
            JSONObject reply = call("BeginAuthSessionViaCredentials", true, new JSONObject()
                    .put("account_name", account).put("encrypted_password", encrypted)
                    .put("encryption_timestamp", key.getString("timestamp")).put("persistence", 1)
                    .put("platform_type", STEAM_CLIENT).put("device_details", device));
            SteamAuth auth = new SteamAuth();
            auth.clientId = reply.getString("client_id");
            auth.requestId = reply.getString("request_id");
            auth.steamId = reply.getString("steamid");
            JSONArray allowed = reply.optJSONArray("allowed_confirmations");
            for (int i = 0; allowed != null && i < allowed.length(); i++) {
                int type = allowed.getJSONObject(i).optInt("confirmation_type");
                if (type == APP_APPROVAL) auth.approval = true;
                if (type == EMAIL_CODE || type == DEVICE_CODE) auth.codeType = type;
            }
            return auth;
        } catch (GeneralSecurityException | JSONException e) {
            throw new IOException("Unexpected answer from Steam", e);
        }
    }

    boolean wantsApproval() { return approval; }

    boolean acceptsCode() { return codeType != 0; }

    void submitCode(String code) throws IOException {
        try {
            call("UpdateAuthSessionWithSteamGuardCode", true, new JSONObject().put("client_id", clientId)
                    .put("steamid", steamId).put("code", code).put("code_type", codeType));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Returns the finished sign-in, or null while Steam is still waiting for the user. */
    SteamLogin poll() throws IOException {
        try {
            JSONObject reply = call("PollAuthSessionStatus", true,
                    new JSONObject().put("client_id", clientId).put("request_id", requestId));
            clientId = reply.optString("new_client_id", clientId);
            String token = reply.optString("refresh_token");
            if (token.isEmpty()) return null;
            return new SteamLogin(reply.getString("account_name"), token, Long.parseLong(steamId));
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from Steam", e);
        }
    }

    private static JSONObject call(String method, boolean post, JSONObject input) throws IOException, JSONException {
        String query = "input_json=" + URLEncoder.encode(input.toString(), "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + method + "/v1/" + (post ? "" : "?" + query))
                .openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        try {
            if (post) {
                c.setDoOutput(true);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(query.getBytes(StandardCharsets.UTF_8));
                }
            }
            int result = c.getHeaderFieldInt("x-eresult", 1);
            if (result == 5) throw new IOException("Steam rejected the account name or password");
            if (result == 84) throw new IOException("Too many attempts; wait a while and try again");
            if (result == 65 || result == 88) throw new IOException("Wrong Steam Guard code");
            if (result != 1) throw new IOException("Steam sign-in failed (result " + result + ")");
            try (InputStream in = c.getInputStream()) {
                return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getJSONObject("response");
            }
        } finally {
            c.disconnect();
        }
    }
}
