/*
 * Native methods present in the game's "-FAIR" build of steamworks4j but not in
 * upstream. Every one forwards to Valve's Steamworks SDK.
 *
 * Signatures come from the Java declarations in the wrapper jar. The jar does not
 * say what each argument means, so argument roles follow upstream steamworks4j and
 * SDK conventions.
 */
#include "SteamCallbackAdapter.h"

#include <jni.h>
#include <steam_api.h>
#include <isteamnetworkingmessages.h>
#include <isteamnetworkingutils.h>

#include <vector>

#define NATIVE(type, cls, name) \
    extern "C" JNIEXPORT type JNICALL Java_com_codedisaster_steamworks_##cls##_##name

/* ------------------------------------------------------------------ callbacks */

class SteamAppsCallback : public SteamCallbackAdapter {
public:
    SteamAppsCallback(JNIEnv *env, jobject callback)
            : SteamCallbackAdapter(env, callback), m_dlcInstalled(this, &SteamAppsCallback::onDlcInstalled) {}

    STEAM_CALLBACK(SteamAppsCallback, onDlcInstalled, DlcInstalled_t, m_dlcInstalled);
};

void SteamAppsCallback::onDlcInstalled(DlcInstalled_t *data) {
    invokeCallback({
        callVoidMethod(env, "onDLCInstalled", "(I)V", (jint) data->m_nAppID);
    });
}

class SteamNetworkingMessagesCallback : public SteamCallbackAdapter {
public:
    SteamNetworkingMessagesCallback(JNIEnv *env, jobject callback)
            : SteamCallbackAdapter(env, callback),
              m_request(this, &SteamNetworkingMessagesCallback::onRequest),
              m_failed(this, &SteamNetworkingMessagesCallback::onFailed) {}

    STEAM_CALLBACK(SteamNetworkingMessagesCallback, onRequest, SteamNetworkingMessagesSessionRequest_t, m_request);
    STEAM_CALLBACK(SteamNetworkingMessagesCallback, onFailed, SteamNetworkingMessagesSessionFailed_t, m_failed);
};

void SteamNetworkingMessagesCallback::onRequest(SteamNetworkingMessagesSessionRequest_t *data) {
    invokeCallback({
        callVoidMethod(env, "onSteamNetworkingMessagesSessionRequest", "(J)V",
                       (jlong) data->m_identityRemote.GetSteamID64());
    });
}

void SteamNetworkingMessagesCallback::onFailed(SteamNetworkingMessagesSessionFailed_t *data) {
    invokeCallback({
        callVoidMethod(env, "onSteamNetworkingMessagesSessionFailed", "(J)V",
                       (jlong) data->m_info.m_identityRemote.GetSteamID64());
    });
}

class SteamNetworkingUtilsCallback : public SteamCallbackAdapter {
public:
    static SteamNetworkingUtilsCallback *hooked;

    SteamNetworkingUtilsCallback(JNIEnv *env, jobject callback) : SteamCallbackAdapter(env, callback) {}

    ~SteamNetworkingUtilsCallback() override {
        if (hooked == this) {
            SteamNetworkingUtils()->SetDebugOutputFunction(k_ESteamNetworkingSocketsDebugOutputType_None, nullptr);
            hooked = nullptr;
        }
    }

    void onDebugOutput(int type, const char *message) {
        invokeCallback({
            jstring text = env->NewStringUTF(message);
            callVoidMethod(env, "onDebugOutput", "(ILjava/lang/String;)V", (jint) type, text);
            env->DeleteLocalRef(text);
        });
    }
};

SteamNetworkingUtilsCallback *SteamNetworkingUtilsCallback::hooked = nullptr;

static void debugOutput(ESteamNetworkingSocketsDebugOutputType type, const char *message) {
    if (SteamNetworkingUtilsCallback::hooked) SteamNetworkingUtilsCallback::hooked->onDebugOutput(type, message);
}

/* The Java side frees these through upstream's deleteCallback (virtual destructor). */

NATIVE(jlong, SteamAppsNative, createCallback)(JNIEnv *env, jclass, jobject callback) {
    return (jlong) (intp) new SteamAppsCallback(env, callback);
}

NATIVE(jlong, SteamNetworkingMessagesNative, createCallback)(JNIEnv *env, jclass, jobject callback) {
    return (jlong) (intp) new SteamNetworkingMessagesCallback(env, callback);
}

NATIVE(jlong, SteamNetworkingUtilsNative, createCallback)(JNIEnv *env, jclass, jobject callback) {
    return (jlong) (intp) new SteamNetworkingUtilsCallback(env, callback);
}

NATIVE(void, SteamNetworkingUtilsNative, enableDebugOutputHook)(JNIEnv *, jclass, jlong adapter,
                                                                jboolean enabled, jint level) {
    SteamNetworkingUtilsCallback::hooked = enabled ? (SteamNetworkingUtilsCallback *) (intp) adapter : nullptr;
    SteamNetworkingUtils()->SetDebugOutputFunction(
            enabled ? (ESteamNetworkingSocketsDebugOutputType) level : k_ESteamNetworkingSocketsDebugOutputType_None,
            enabled ? &debugOutput : nullptr);
}

/* ------------------------------------------------------------------ networking messages */

static SteamNetworkingIdentity identityOf(jlong steamID) {
    SteamNetworkingIdentity identity;
    identity.SetSteamID64((uint64) steamID);
    return identity;
}

NATIVE(jint, SteamNetworkingMessagesNative, sendMessageToUser)(JNIEnv *env, jclass, jlong remote, jobject data,
                                                               jint offset, jint size, jint flags, jint channel) {
    char *base = (char *) env->GetDirectBufferAddress(data);
    if (!base || offset < 0 || size < 0 || (jlong) offset + size > env->GetDirectBufferCapacity(data))
        return k_EResultInvalidParam;
    SteamNetworkingIdentity identity = identityOf(remote);
    return SteamNetworkingMessages()->SendMessageToUser(identity, base + offset, (uint32) size, flags, channel);
}

NATIVE(jint, SteamNetworkingMessagesNative, receiveMessagesOnChannel)(JNIEnv *env, jclass, jint channel,
                                                                      jobjectArray out, jint maxMessages) {
    jint capacity = env->GetArrayLength(out);
    if (maxMessages < capacity) capacity = maxMessages;
    if (capacity <= 0) return 0;

    /* Look the class up before taking messages, so a failure leaks none. */
    jclass type = env->FindClass("com/codedisaster/steamworks/SteamNetworkingMessage");
    if (!type) return 0;
    jmethodID constructor = env->GetMethodID(type, "<init>", "(JLjava/nio/ByteBuffer;IIJ)V");
    if (!constructor) return 0;

    std::vector<SteamNetworkingMessage_t *> messages(capacity);
    int count = SteamNetworkingMessages()->ReceiveMessagesOnChannel(channel, messages.data(), capacity);
    int stored = 0;
    for (int i = 0; i < count; i++) {
        SteamNetworkingMessage_t *message = messages[i];
        if (env->ExceptionCheck()) {
            message->Release();
            continue;
        }
        /* The buffer points into Steam's message and stays valid until releaseMessage. */
        jobject data = env->NewDirectByteBuffer(message->m_pData, message->m_cbSize);
        jobject wrapped = data ? env->NewObject(type, constructor, (jlong) (intp) message, data,
                                                (jint) message->m_cbSize, (jint) message->m_nChannel,
                                                (jlong) message->m_identityPeer.GetSteamID64())
                               : nullptr;
        if (wrapped) env->SetObjectArrayElement(out, stored++, wrapped);
        else message->Release();
        env->DeleteLocalRef(wrapped);
        env->DeleteLocalRef(data);
    }
    return stored;
}

NATIVE(void, SteamNetworkingMessagesNative, releaseMessage)(JNIEnv *, jclass, jlong message) {
    if (message) ((SteamNetworkingMessage_t *) (intp) message)->Release();
}

NATIVE(jboolean, SteamNetworkingMessagesNative, acceptSessionWithUser)(JNIEnv *, jclass, jlong remote) {
    return SteamNetworkingMessages()->AcceptSessionWithUser(identityOf(remote));
}

NATIVE(jboolean, SteamNetworkingMessagesNative, closeSessionWithUser)(JNIEnv *, jclass, jlong remote) {
    return SteamNetworkingMessages()->CloseSessionWithUser(identityOf(remote));
}

NATIVE(jboolean, SteamNetworkingMessagesNative, closeChannelWithUser)(JNIEnv *, jclass, jlong remote, jint channel) {
    return SteamNetworkingMessages()->CloseChannelWithUser(identityOf(remote), channel);
}

/* ------------------------------------------------------------------ controller action layers */

NATIVE(void, SteamControllerNative, activateActionSetLayer)(JNIEnv *, jclass, jlong controller, jlong layer) {
    SteamController()->ActivateActionSetLayer((ControllerHandle_t) controller, (ControllerActionSetHandle_t) layer);
}

NATIVE(void, SteamControllerNative, deactivateActionSetLayer)(JNIEnv *, jclass, jlong controller, jlong layer) {
    SteamController()->DeactivateActionSetLayer((ControllerHandle_t) controller, (ControllerActionSetHandle_t) layer);
}

NATIVE(void, SteamControllerNative, deactivateAllActionSetLayers)(JNIEnv *, jclass, jlong controller) {
    SteamController()->DeactivateAllActionSetLayers((ControllerHandle_t) controller);
}

NATIVE(jint, SteamControllerNative, getActiveActionSetLayers)(JNIEnv *env, jclass, jlong controller,
                                                              jlongArray out) {
    ControllerActionSetHandle_t layers[STEAM_CONTROLLER_MAX_ACTIVE_LAYERS];
    int count = SteamController()->GetActiveActionSetLayers((ControllerHandle_t) controller, layers);
    jint length = env->GetArrayLength(out);
    if (count > length) count = length;
    for (int i = 0; i < count; i++) {
        jlong handle = (jlong) layers[i];
        env->SetLongArrayRegion(out, i, 1, &handle);
    }
    return count;
}

/* ------------------------------------------------------------------ achievements, text input */

NATIVE(jboolean, SteamUserStatsNative, getAchievementAndUnlockTime)(JNIEnv *env, jclass, jstring name,
                                                                    jbooleanArray achievedOut,
                                                                    jlongArray timeOut) {
    const char *chars = env->GetStringUTFChars(name, nullptr);
    if (!chars) return JNI_FALSE;
    bool achieved = false;
    uint32 unlocked = 0;
    bool ok = SteamUserStats()->GetAchievementAndUnlockTime(chars, &achieved, &unlocked);
    env->ReleaseStringUTFChars(name, chars);
    if (ok) {
        jboolean value = achieved;
        jlong time = unlocked;
        env->SetBooleanArrayRegion(achievedOut, 0, 1, &value);
        env->SetLongArrayRegion(timeOut, 0, 1, &time);
    }
    return ok;
}

NATIVE(jboolean, SteamUtilsNative, showGamepadTextInput)(JNIEnv *env, jclass, jint inputMode, jint lineMode,
                                                         jstring description, jint maxChars, jstring existing) {
    const char *title = env->GetStringUTFChars(description, nullptr);
    const char *text = env->GetStringUTFChars(existing, nullptr);
    bool shown = title && text && SteamUtils()->ShowGamepadTextInput(
            (EGamepadTextInputMode) inputMode, (EGamepadTextInputLineMode) lineMode, title, (uint32) maxChars, text);
    if (title) env->ReleaseStringUTFChars(description, title);
    if (text) env->ReleaseStringUTFChars(existing, text);
    return shown;
}

NATIVE(jint, SteamUtilsNative, getEnteredGamepadTextLength)(JNIEnv *, jclass) {
    return (jint) SteamUtils()->GetEnteredGamepadTextLength();
}

NATIVE(jstring, SteamUtilsNative, getEnteredGamepadTextInput)(JNIEnv *env, jclass, jint length) {
    std::vector<char> buffer((length > 0 ? length : 0) + 1, '\0');
    if (!SteamUtils()->GetEnteredGamepadTextInput(buffer.data(), (uint32) buffer.size())) buffer[0] = '\0';
    buffer.back() = '\0';
    return env->NewStringUTF(buffer.data());
}
