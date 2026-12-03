package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Named configuration storage; only authenticated ciphertext is persisted for the API key. */
public final class ConfigVault {
    private static final String PREFS = "agent_config";
    private static final String KEY_ALIAS = "fun.sdansku.jingjing.agent_config.aes_gcm.v1";
    private static final String IV = "api_key_iv";
    private static final String CIPHERTEXT = "api_key_ciphertext";
    // Optional backup endpoint; its key reuses the same key alias and AES-GCM helpers.
    private static final String BACKUP_ENDPOINT = "backup_endpoint";
    private static final String BACKUP_MODEL = "backup_model";
    private static final String BACKUP_IV = "backup_key_iv";
    private static final String BACKUP_CIPHERTEXT = "backup_key_ciphertext";
    private static final String VOICE_IV = "voice_key_iv";
    private static final String VOICE_CIPHERTEXT = "voice_key_ciphertext";
    /** 向量模型名（OpenAI 兼容 /embeddings 的 model 字段）；空 = 不启用向量召回。 */
    private static final String EMBEDDING_MODEL = "embedding_model";
    /** 向量接口基址；空 = 从主 endpoint 推导 /embeddings。 */
    private static final String EMBEDDING_ENDPOINT = "embedding_endpoint";
    private static final byte[] AAD =
            "fun.sdansku.jingjing/agent_config/api_key/v1".getBytes(StandardCharsets.UTF_8);
    private static final String DEFAULT_PERSONA = PersonaStore.DEFAULT_PERSONA;
    /**
     * The only lock this class takes. Do NOT re-add method-level synchronized:
     * with both locks, put() held LOCK while editor.commit() synchronously fired the
     * SharedPreferences listener, which reached back into a *different* vault instance
     * and blocked on its monitor while that thread waited for LOCK - an ABBA deadlock
     * that ANR'd SettingsActivity on 2026-12-01 12:04:39 (main thread blocked in ready(),
     * worker blocked on LOCK). One lock, one order, no deadlock.
     */
    private static final Object LOCK = new Object();
    private final SharedPreferences prefs;

    public ConfigVault(Context context) {
        if (context == null) throw new IllegalArgumentException("Context is required.");
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The caller validates the complete HTTPS URL; this class never appends a path. */
    public void put(String url, String apiKey, String model, String persona) {
        if (url == null || url.trim().isEmpty() || model == null || model.trim().isEmpty()) {
            throw new IllegalArgumentException("Endpoint and model are required.");
        }
        synchronized (LOCK) {
            String token = apiKey == null ? "" : apiKey.trim();
            String encodedIv = null;
            String encodedCiphertext = null;
            if (token.isEmpty()) {
                // Authenticate before retaining: missing, restored or damaged keys are not usable.
                if (readApiKey().isEmpty()) {
                    throw new IllegalArgumentException("An API key is required.");
                }
            } else {
                String[] sealed = seal(token);
                encodedIv = sealed[0];
                encodedCiphertext = sealed[1];
            }
            SharedPreferences.Editor editor = prefs.edit()
                    .putString("endpoint", url.trim())
                    .putString("model", model.trim())
                    .putString("persona", persona == null || persona.trim().isEmpty()
                            ? DEFAULT_PERSONA : persona);
            if (encodedCiphertext != null) {
                editor.putString(IV, encodedIv).putString(CIPHERTEXT, encodedCiphertext);
            }
            if (!editor.commit()) {
                throw new IllegalStateException("Could not save configuration.");
            }
        }
    }

    public static final class Snapshot {
        public final String endpoint, apiKey, model, persona;
        /** 向量模型名；空串表示没配，记忆召回退回关键词匹配。 */
        public final String embeddingModel;
        /** 向量接口基址；空串表示沿用主 endpoint 推导。 */
        public final String embeddingEndpoint;
        private Snapshot(String e,String k,String m,String p){this(e,k,m,p,"","");}
        private Snapshot(String e,String k,String m,String p,String v){
            this(e,k,m,p,v,"");
        }
        private Snapshot(String e,String k,String m,String p,String v,String ve){
            endpoint=e;apiKey=k;model=m;persona=p;
            embeddingModel=v==null?"":v.trim();
            embeddingEndpoint=ve==null?"":ve.trim();
        }
    }
    public Snapshot snapshot(){
        synchronized(LOCK){return new Snapshot(prefs.getString("endpoint",""),readApiKey(),prefs.getString("model",""),prefs.getString("persona",DEFAULT_PERSONA),prefs.getString(EMBEDDING_MODEL,""),prefs.getString(EMBEDDING_ENDPOINT,""));}
    }

    /** 向量模型单独存，不跟主模型绑定：换 chat 模型不该把记忆索引废掉。 */
    public void putEmbeddingModel(String model) {
        synchronized (LOCK) {
            prefs.edit().putString(EMBEDDING_MODEL, model == null ? "" : model.trim()).commit();
        }
    }

    public String embeddingModel() {
        synchronized (LOCK) {
            String v = prefs.getString(EMBEDDING_MODEL, "");
            return v == null ? "" : v.trim();
        }
    }

    /** 向量接口基址（例如 https://sdansku.fun/embed/v1）；空则从主 endpoint 推导。 */
    public String embeddingEndpoint() {
        synchronized (LOCK) {
            String v = prefs.getString(EMBEDDING_ENDPOINT, "");
            return v == null ? "" : v.trim();
        }
    }

    /**
     * Optional fallback model. An empty key keeps the stored backup key; an empty
     * endpoint and model clear the backup chain without touching the primary one.
     */
    public void putBackup(String url, String apiKey, String model) {
        synchronized (LOCK) {
            String urlText = url == null ? "" : url.trim();
            String modelText = model == null ? "" : model.trim();
            String token = apiKey == null ? "" : apiKey.trim();
            if (urlText.isEmpty() && modelText.isEmpty()) {
                if (!prefs.edit().remove(BACKUP_ENDPOINT).remove(BACKUP_MODEL)
                        .remove(BACKUP_IV).remove(BACKUP_CIPHERTEXT).commit()) {
                    throw new IllegalStateException("Could not save configuration.");
                }
                return;
            }
            if (urlText.isEmpty() || modelText.isEmpty()) {
                throw new IllegalArgumentException("Backup endpoint and model are required.");
            }
            String[] sealed = null;
            if (token.isEmpty()) {
                // Authenticate before retaining: missing, restored or damaged keys are not usable.
                if (open(BACKUP_IV, BACKUP_CIPHERTEXT).isEmpty()) {
                    throw new IllegalArgumentException("A backup API key is required.");
                }
            } else {
                sealed = seal(token);
            }
            SharedPreferences.Editor editor = prefs.edit()
                    .putString(BACKUP_ENDPOINT, urlText)
                    .putString(BACKUP_MODEL, modelText);
            if (sealed != null) {
                editor.putString(BACKUP_IV, sealed[0]).putString(BACKUP_CIPHERTEXT, sealed[1]);
            }
            if (!editor.commit()) {
                throw new IllegalStateException("Could not save configuration.");
            }
        }
    }

    /** Backup chain; every field is empty when no backup is configured. */
    public void putVoice(String sttUrl, String sttModel, String ttsUrl, String ttsModel, String ttsVoice, String voiceKey) {
        synchronized (LOCK) {
            SharedPreferences.Editor ed = prefs.edit()
                    .putString("stt_endpoint", sttUrl == null ? "" : sttUrl.trim())
                    .putString("stt_model", sttModel == null ? "" : sttModel.trim())
                    .putString("tts_endpoint", ttsUrl == null ? "" : ttsUrl.trim())
                    .putString("tts_model", ttsModel == null ? "" : ttsModel.trim())
                    .putString("tts_voice", ttsVoice == null ? "" : ttsVoice.trim());
            String k = voiceKey == null ? "" : voiceKey.trim();
            if ("-".equals(k)) {
                ed.remove(VOICE_IV).remove(VOICE_CIPHERTEXT);
            } else if (!k.isEmpty()) {
                String[] sealed = seal(k);
                ed.putString(VOICE_IV, sealed[0]).putString(VOICE_CIPHERTEXT, sealed[1]);
            }
            if (!ed.commit()) throw new IllegalStateException("Could not save voice config.");
        }
    }

    public String voiceKeyOrPrimary() {
        synchronized (LOCK) {
            String v = open(VOICE_IV, VOICE_CIPHERTEXT);
            return (v == null || v.isEmpty()) ? readApiKey() : v;
        }
    }

    public Snapshot backupSnapshot() {
        synchronized (LOCK) {
            String endpoint = prefs.getString(BACKUP_ENDPOINT, "");
            String model = prefs.getString(BACKUP_MODEL, "");
            String key = endpoint.trim().isEmpty() || model.trim().isEmpty()
                    ? "" : open(BACKUP_IV, BACKUP_CIPHERTEXT);
            return new Snapshot(endpoint, key, model, "");
        }
    }

    public String endpoint() {
        synchronized (LOCK) {
            return prefs.getString("endpoint", "");
        }
    }

    /** Returns empty only when no key is saved; unreadable credentials are rejected. */
    public String apiKey() {
        synchronized (LOCK) {
            return readApiKey();
        }
    }

    public String model() {
        synchronized (LOCK) {
            return prefs.getString("model", "");
        }
    }

    public String persona() {
        synchronized (LOCK) {
            String value = prefs.getString("persona", DEFAULT_PERSONA);
            return value == null || value.trim().isEmpty() ? DEFAULT_PERSONA : value;
        }
    }

    public boolean ready() {
        synchronized (LOCK) {
            try {
                String endpoint = prefs.getString("endpoint", "");
                String model = prefs.getString("model", "");
                return endpoint != null && !endpoint.trim().isEmpty()
                        && model != null && !model.trim().isEmpty()
                        && !readApiKey().isEmpty();
            } catch (RuntimeException e) {
                return false;
            }
        }
    }

    // Must be called under LOCK. Never generate a replacement key when decrypting.
    private String readApiKey() {
        return open(IV, CIPHERTEXT);
    }

    // Must be called under LOCK. Never generate a replacement key when decrypting.
    private String open(String ivName, String cipherName) {
        try {
            String encodedIv = prefs.getString(ivName, null);
            String encodedCiphertext = prefs.getString(cipherName, null);
            if (encodedIv == null && encodedCiphertext == null) return "";
            if (encodedIv == null || encodedCiphertext == null) {
                throw new GeneralSecurityException();
            }
            byte[] iv = Base64.decode(encodedIv, Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(encodedCiphertext, Base64.NO_WRAP);
            if (iv.length != 12 || encrypted.length <= 16) {
                throw new GeneralSecurityException();
            }
            Key key = keyStore().getKey(KEY_ALIAS, null);
            if (!(key instanceof SecretKey)) throw new GeneralSecurityException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(AAD);
            String token = new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
            if (token.trim().isEmpty()) throw new GeneralSecurityException();
            return token;
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            // No logging, plaintext fallback, or exception cause containing sensitive data.
            throw credentialFailure();
        }
    }

    /** Seals a token with the AndroidKeyStore AES-GCM key; returns {iv, ciphertext} in Base64. */
    private static String[] seal(String token) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            // AndroidKeyStore generates a fresh random IV for every encryption.
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey());
            cipher.updateAAD(AAD);
            byte[] encrypted = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != 12) {
                throw new GeneralSecurityException();
            }
            return new String[]{Base64.encodeToString(iv, Base64.NO_WRAP),
                    Base64.encodeToString(encrypted, Base64.NO_WRAP)};
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            throw credentialFailure();
        }
    }

    private static KeyStore keyStore() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    private static SecretKey encryptionKey() throws GeneralSecurityException, IOException {
        KeyStore store = keyStore();
        if (store.containsAlias(KEY_ALIAS)) {
            Key key = store.getKey(KEY_ALIAS, null);
            if (!(key instanceof SecretKey)) throw new GeneralSecurityException();
            return (SecretKey) key;
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        // The AndroidKeyStore key remains nonexportable; no key bytes are requested.
        return generator.generateKey();
    }

    private static IllegalStateException credentialFailure() {
        return new IllegalStateException("Stored credentials are unavailable; enter the API key again.");
    }
}
