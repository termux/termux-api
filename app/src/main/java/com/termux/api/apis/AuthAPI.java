package com.termux.api.apis;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.JsonWriter;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.CreateCredentialResponse;
import androidx.credentials.CreatePasswordRequest;
import androidx.credentials.CreatePublicKeyCredentialRequest;
import androidx.credentials.CreatePublicKeyCredentialResponse;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.GetPasswordOption;
import androidx.credentials.GetPublicKeyCredentialOption;
import androidx.credentials.PasswordCredential;
import androidx.credentials.PublicKeyCredential;
import androidx.credentials.SignalAllAcceptedCredentialIdsRequest;
import androidx.credentials.SignalCredentialStateRequest;
import androidx.credentials.SignalCredentialStateResponse;
import androidx.credentials.SignalCurrentUserDetailsRequest;
import androidx.credentials.SignalUnknownCredentialRequest;
import androidx.credentials.exceptions.ClearCredentialException;
import androidx.credentials.exceptions.CreateCredentialException;
import androidx.credentials.exceptions.GetCredentialException;
import androidx.credentials.exceptions.publickeycredential.SignalCredentialStateException;
import androidx.fragment.app.FragmentActivity;

import com.termux.api.util.ResultReturner;

import org.json.JSONObject;

import java.util.Collections;
import java.util.concurrent.Executor;

/**
 * Device-credential/biometric and passkey authentication for Termux.
 *
 * This is intentionally part of Termux:API rather than a separate helper so it
 * reuses TermuxApiReceiver, ResultReturner, the Termux UID/signature, and the
 * same Termux CLI distribution path.
 */
public class AuthAPI {

    public static final String ACTION_BIOMETRIC = "biometric";
    public static final String ACTION_PASSWORD_GET = "password_get";
    public static final String ACTION_PASSWORD_STORE = "password_store";
    public static final String ACTION_PASSKEY = "passkey";
    public static final String ACTION_PASSKEY_CREATE = "passkey_create";
    public static final String ACTION_PASSKEY_CLEAR = "passkey_clear";
    public static final String ACTION_SIGNAL_UNKNOWN = "passkey_unknown";
    public static final String ACTION_SIGNAL_ACCEPTED = "passkey_accepted";
    public static final String ACTION_SIGNAL_USER = "passkey_user";
    public static final String ACTION_STATUS = "status";

    private static final String LOG_TAG = "TermuxApiAuth";
    private static final int BIOMETRIC_TIMEOUT_SECONDS = 120;
    private static final int QUICK_ACTION_TIMEOUT_SECONDS = 10;

    public static void onReceive(Context context, Intent intent) {
        String action = intent.getStringExtra("auth_action");
        if (action == null) {
            action = ACTION_BIOMETRIC;
        }

        switch (action) {
            case ACTION_STATUS:
                postStatus(context, intent);
                break;
            case ACTION_PASSKEY:
            case ACTION_PASSKEY_CREATE:
            case ACTION_PASSKEY_CLEAR:
            case ACTION_SIGNAL_UNKNOWN:
            case ACTION_SIGNAL_ACCEPTED:
            case ACTION_SIGNAL_USER:
            case ACTION_PASSWORD_GET:
            case ACTION_PASSWORD_STORE:
                startActivity(context, intent);
                break;
            case ACTION_BIOMETRIC:
            default:
                startActivity(context, intent);
                break;
        }
    }

    private static void startActivity(Context context, Intent intent) {
        Intent authIntent = new Intent(context, AuthActivity.class);
        Bundle extras = intent.getExtras();
        if (extras != null) {
            authIntent.putExtras(extras);
        }
        authIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(authIntent);
    }

    private static void postStatus(Context context, Intent intent) {
        BiometricManager manager = BiometricManager.from(context);
        boolean biometricAvailable = manager.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS;
        boolean deviceCredentialAvailable = manager.canAuthenticate(
            BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS;
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        boolean deviceSecure = keyguard != null && keyguard.isDeviceSecure();

        ResultReturner.returnData(context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginObject();
                out.name("ok").value(true);
                out.name("biometric_available").value(biometricAvailable);
                out.name("device_credential_available").value(deviceCredentialAvailable);
                out.name("device_secure").value(deviceSecure);
                out.endObject();
            }
        });
    }

    static void postResult(Context context, Intent intent, boolean authenticated,
                           String error, String responseJson) {
        ResultReturner.returnData(context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginObject();
                out.name("ok").value(true);
                out.name("authenticated").value(authenticated);
                if (error != null) {
                    out.name("error").value(error);
                }
                if (responseJson != null) {
                    out.name("response_json").value(responseJson);
                }
                out.endObject();
            }
        });
    }

    public static class AuthActivity extends FragmentActivity {

        private boolean posted = false;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final Runnable timeoutRunnable = () -> {
            if (!posted) {
                Log.w(LOG_TAG, "auth timeout");
                post(false, "auth_timeout", null);
            }
        };

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            String action = getIntent().getStringExtra("auth_action");
            Log.i(LOG_TAG, "AuthActivity action=" + action);
            long timeoutSeconds;
            if (ACTION_PASSKEY_CLEAR.equals(action)
                || ACTION_SIGNAL_UNKNOWN.equals(action)
                || ACTION_SIGNAL_ACCEPTED.equals(action)
                || ACTION_SIGNAL_USER.equals(action)) {
                timeoutSeconds = QUICK_ACTION_TIMEOUT_SECONDS;
            } else {
                timeoutSeconds = BIOMETRIC_TIMEOUT_SECONDS;
            }
            handler.postDelayed(timeoutRunnable, timeoutSeconds * 1000L);

            if (ACTION_PASSWORD_STORE.equals(action)) {
                startPasswordStore();
            } else if (ACTION_PASSWORD_GET.equals(action)) {
                startPasswordGet();
            } else if (ACTION_PASSKEY_CREATE.equals(action)) {
                startPasskeyCreate();
            } else if (ACTION_PASSKEY.equals(action)) {
                startPasskey();
            } else if (ACTION_PASSKEY_CLEAR.equals(action)) {
                startPasskeyClear();
            } else if (ACTION_SIGNAL_UNKNOWN.equals(action)
                || ACTION_SIGNAL_ACCEPTED.equals(action)
                || ACTION_SIGNAL_USER.equals(action)) {
                startSignal(action);
            } else {
                startBiometric();
            }
        }

        private void startBiometric() {
            int allowed = BiometricManager.Authenticators.BIOMETRIC_STRONG
                | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
            int canAuthenticate = BiometricManager.from(this).canAuthenticate(allowed);
            if (canAuthenticate != BiometricManager.BIOMETRIC_SUCCESS) {
                post(false, "biometric_unavailable_" + canAuthenticate, null);
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(this);
            BiometricPrompt prompt = new BiometricPrompt(this, executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(
                        @NonNull BiometricPrompt.AuthenticationResult result) {
                        post(true, null, null);
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                        post(false, "biometric_error_" + errorCode + ": " + errString, null);
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // Keep the prompt open; the user may retry.
                    }
                });

            String reason = getIntent().getStringExtra("reason");
            if (reason == null || reason.isEmpty()) {
                reason = "Authenticate for Termux";
            }

            BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Termux Auth")
                .setSubtitle(reason)
                .setAllowedAuthenticators(allowed)
                .build();
            prompt.authenticate(promptInfo);
        }

        private void startPasswordStore() {
            String username = getIntent().getStringExtra("username");
            if (username == null || username.isEmpty()) {
                post(false, "missing_username", null);
                return;
            }
            String password = getIntent().getStringExtra("password");
            if (password == null || password.isEmpty()) {
                try {
                    String input = ResultReturner.readStringInput(this, getIntent());
                    if (input != null) {
                        password = input;
                    }
                } catch (Exception e) {
                    post(false, "password_input_error: " + e.getMessage(), null);
                    return;
                }
            }
            if (password == null || password.isEmpty()) {
                post(false, "missing_password", null);
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(this);
            CancellationSignal cancellationSignal = new CancellationSignal();
            CreatePasswordRequest request;
            try {
                request = new CreatePasswordRequest(username, password);
            } catch (IllegalArgumentException e) {
                post(false, "password_store_error: " + e.getMessage(), null);
                return;
            }
            CredentialManager.create(this).createCredentialAsync(
                this,
                request,
                cancellationSignal,
                executor,
                new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
                    @Override
                    public void onResult(CreateCredentialResponse result) {
                        try {
                            JSONObject payload = new JSONObject();
                            payload.put("username", username);
                            payload.put("stored", true);
                            post(true, null, payload.toString());
                        } catch (Exception e) {
                            post(false, "password_store_result_error", null);
                        }
                    }

                    @Override
                    public void onError(@NonNull CreateCredentialException e) {
                        post(false, "password_store_error: " + e.getMessage(), null);
                    }
                });
        }

        private void startPasswordGet() {
            String username = getIntent().getStringExtra("username");
            if (username == null || username.isEmpty()) {
                post(false, "missing_username", null);
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(this);
            CancellationSignal cancellationSignal = new CancellationSignal();
            GetCredentialRequest request = new GetCredentialRequest.Builder()
                .addCredentialOption(new GetPasswordOption(
                    Collections.singleton(username), false, Collections.emptySet()))
                .build();
            CredentialManager.create(this).getCredentialAsync(
                this,
                request,
                cancellationSignal,
                executor,
                new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                    @Override
                    public void onResult(GetCredentialResponse result) {
                        Credential credential = result.getCredential();
                        if (credential instanceof PasswordCredential) {
                            PasswordCredential passwordCredential = (PasswordCredential) credential;
                            try {
                                JSONObject payload = new JSONObject();
                                payload.put("username", passwordCredential.getId());
                                payload.put("password", passwordCredential.getPassword());
                                post(true, null, payload.toString());
                            } catch (Exception e) {
                                post(false, "password_get_result_error", null);
                            }
                        } else {
                            post(false, "unexpected_credential_type", null);
                        }
                    }

                    @Override
                    public void onError(@NonNull GetCredentialException e) {
                        post(false, "password_get_error: " + e.getMessage(), null);
                    }
                });
        }

        private void startPasskeyClear() {
            Executor executor = ContextCompat.getMainExecutor(this);
            CredentialManager.create(this).clearCredentialStateAsync(
                new ClearCredentialStateRequest(),
                new CancellationSignal(),
                executor,
                new CredentialManagerCallback<Void, ClearCredentialException>() {
                    @Override
                    public void onResult(Void result) {
                        post(true, null, null);
                    }

                    @Override
                    public void onError(@NonNull ClearCredentialException e) {
                        post(false, "passkey_clear_error: " + e.getMessage(), null);
                    }
                });
        }

        private void startSignal(String action) {
            String requestJson = getIntent().getStringExtra("request");
            if (requestJson == null || requestJson.isEmpty()) {
                post(false, "missing_request_json", null);
                return;
            }

            SignalCredentialStateRequest request;
            try {
                if (ACTION_SIGNAL_UNKNOWN.equals(action)) {
                    request = new SignalUnknownCredentialRequest(requestJson);
                } else if (ACTION_SIGNAL_ACCEPTED.equals(action)) {
                    request = new SignalAllAcceptedCredentialIdsRequest(requestJson);
                } else {
                    request = new SignalCurrentUserDetailsRequest(requestJson);
                }
            } catch (IllegalArgumentException e) {
                post(false, "passkey_signal_error: " + e.getMessage(), null);
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(this);
            CredentialManager.create(this).signalCredentialStateAsync(
                request,
                executor,
                new CredentialManagerCallback<SignalCredentialStateResponse, SignalCredentialStateException>() {
                    @Override
                    public void onResult(SignalCredentialStateResponse result) {
                        post(true, null, null);
                    }

                    @Override
                    public void onError(@NonNull SignalCredentialStateException e) {
                        post(false, "passkey_signal_error: " + e.getMessage(), null);
                    }
                });
        }

        private void startPasskeyCreate() {
            String requestJson = getIntent().getStringExtra("request");
            if (requestJson == null || requestJson.isEmpty()) {
                post(false, "missing_request_json", null);
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(this);
            CancellationSignal cancellationSignal = new CancellationSignal();
            CreatePublicKeyCredentialRequest request = new CreatePublicKeyCredentialRequest(requestJson);

            CredentialManager.create(this).createCredentialAsync(
                this,
                request,
                cancellationSignal,
                executor,
                new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
                    @Override
                    public void onResult(CreateCredentialResponse result) {
                        if (result instanceof CreatePublicKeyCredentialResponse) {
                            post(true, null,
                                ((CreatePublicKeyCredentialResponse) result).getRegistrationResponseJson());
                        } else {
                            post(false, "unexpected_credential_type", null);
                        }
                    }

                    @Override
                    public void onError(@NonNull CreateCredentialException e) {
                        post(false, "passkey_create_error: " + e.getMessage(), null);
                    }
                });
        }

        private void startPasskey() {
            String requestJson = getIntent().getStringExtra("request");
            if (requestJson == null || requestJson.isEmpty()) {
                post(false, "missing_request_json", null);
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(this);
            CancellationSignal cancellationSignal = new CancellationSignal();
            GetCredentialRequest request = new GetCredentialRequest.Builder()
                .addCredentialOption(new GetPublicKeyCredentialOption(requestJson))
                .build();

            CredentialManager.create(this).getCredentialAsync(
                this,
                request,
                cancellationSignal,
                executor,
                new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                    @Override
                    public void onResult(GetCredentialResponse result) {
                        Credential credential = result.getCredential();
                        if (credential instanceof PublicKeyCredential) {
                            post(true, null,
                                ((PublicKeyCredential) credential).getAuthenticationResponseJson());
                        } else {
                            post(false, "unexpected_credential_type", null);
                        }
                    }

                    @Override
                    public void onError(@NonNull GetCredentialException e) {
                        post(false, "passkey_error: " + e.getMessage(), null);
                    }
                });
        }

        private void post(boolean authenticated, String error, String responseJson) {
            if (posted) {
                return;
            }
            posted = true;
            handler.removeCallbacks(timeoutRunnable);
            Log.i(LOG_TAG, "post action=" + getIntent().getStringExtra("auth_action")
                + " authenticated=" + authenticated + " finishing");
            AuthAPI.postResult(this, getIntent(), authenticated, error, responseJson);
            runOnUiThread(() -> {
                setResult(authenticated ? RESULT_OK : RESULT_CANCELED);
                finish();
                Log.i(LOG_TAG, "post finish called, finishing=" + isFinishing());
            });
        }

        @Override
        protected void onDestroy() {
            handler.removeCallbacks(timeoutRunnable);
            if (isFinishing() && !posted) {
                post(false, "auth_cancelled", null);
            }
            super.onDestroy();
        }
    }
}
