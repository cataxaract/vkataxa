package ru.vtosters.lite.utils;

import android.util.Log;
import com.vk.core.network.Network;
import com.vtosters.lite.R;
import org.json.JSONException;
import org.json.JSONObject;
import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.di.singleton.VtOkHttpClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.FormBody;
import okhttp3.Request;
import okhttp3.Response;

import static ru.vtosters.lite.net.Request.makeRequest;
import static ru.vtosters.lite.proxy.ProxyUtils.getApi;
import static ru.vtosters.lite.proxy.ProxyUtils.getOauth;
import static ru.vtosters.lite.utils.AndroidUtils.sendToast;

public class VKMeHandler {
    public static void getVkMeToken(String username, String password) {
        FormBody.a form = new FormBody.a(StandardCharsets.UTF_8);
        form.a("grant_type", "password");
        form.a("client_id", "6146827");
        form.a("client_secret", "qVxWRF1CwHERuIrKBnqe");
        form.a("username", username);
        form.a("password", password);
        form.a("v", "5.131");
        form.a("2fa_supported", "1");

        Request request = new Request.a()
                .b("https://" + getOauth() + "/token")
                .a("Accept", "application/json")
                .a("User-Agent", Network.l.c().a())
                .a(form.a())
                .a();

        VtOkHttpClient.getInstance().a(request).a(new Callback() {
            @Override
            public void a(Call call, IOException e) {
                sendToast(AndroidUtils.getString(R.string.auth_error_vtl));
            }

            @Override
            public void a(Call call, Response response) throws IOException {
                try {
                    String raw = response.a() == null ? "" : response.a().g();
                    JSONObject mainJson = new JSONObject(raw);

                    if (mainJson.has("redirect_uri")) {
                        String redirect_uri = mainJson.getString("redirect_uri");
                        // TODO open redirect_uri and get token
                    } else if (mainJson.has("access_token")) {
                        setToken(mainJson.getString("access_token"));
                    } else if (mainJson.has("error_description")) {
                        String error = mainJson.getString("error_description");
                        Log.d("VKMeHandler", "token error: " + error);
                        sendToast(AndroidUtils.getString(R.string.auth_error_vtl) + ": " + error);
                    }
                } catch (JSONException e) {
                    Log.d("VKMeHandler", "token parse failed");
                } finally {
                    response.close();
                }
            }
        });
    }

    public static void removeToken() {
        Preferences.getPreferences().edit().remove("vkmetoken").commit();
    }

    public static String getToken() {
        return Preferences.getString("vkmetoken");
    }

    public static void setToken(String token) {
        Preferences.getPreferences().edit().putString("vkmetoken", token).commit();
    }

    public static void setPrivacyStatus(String status) {
        // all, friends_and_contacts, only_me
        makeRequest("https://" + getApi() + "/method/account.setPrivacy?" + "v=5.140&key=online&value=" + status + "&https=1",
                getToken(),
                response -> {
                    try {
                        JSONObject mainJson = new JSONObject(response);
                    } catch (JSONException e) {
                        Log.d("VKMeHandler", e.getMessage());
                    }
                });
    }

    public static void getPrivacyStatus() {
        makeRequest("https://" + getApi() + "/method/execute?v=5.140&code=return API.account.getPrivacySettings().settings[22].value.category;",
                getToken(),
                response -> {
                    try {
                        String resp = new JSONObject(response).optString("response");

                        switch (resp) { // TODO make support for privacy
                            case "all":
                            case "friends_and_contacts":
                            case "friends":
                            case "only_me":
                        }

                    } catch (JSONException e) {
                        Log.d("VKMeHandler", e.getMessage());
                    }
                });
    }
}
