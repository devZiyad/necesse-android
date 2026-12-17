"""Edits a copy of upstream's generated sources to match the FAIR jar and SDK 1.65."""
import sys

root = sys.argv[1] + '/'


def sub(name, old, new):
    text = open(root + name).read()
    if old not in text:
        sys.exit(f'{name}: expected text not found: {old!r}')
    open(root + name, 'w').write(text.replace(old, new))


utils = 'com_codedisaster_steamworks_SteamUtilsNative.cpp'
text = open(root + utils).read()
# SDK 1.65 replaced IsSteamRunningOnSteamDeck.
text = text.replace('IsSteamRunningOnSteamDeck();', 'IsRunningOnSteamHardware() == k_ESteamHardwareTypeSteamDeck;')
text = text.replace('GetSteamHardwareType() == k_', 'IsRunningOnSteamHardware() == k_')
open(root + utils, 'w').write(text)

# The FAIR jar drops the includeLocallyDisabled argument from two UGC methods.
ugc = 'com_codedisaster_steamworks_SteamUGCNative.cpp'
sub(ugc, '_getNumSubscribedItems(JNIEnv* env, jclass clazz, jboolean includeLocallyDisabled)',
    '_getNumSubscribedItems(JNIEnv* env, jclass clazz)')
sub(ugc, 'GetNumSubscribedItems(includeLocallyDisabled)', 'GetNumSubscribedItems()')
sub(ugc, 'jint maxEntries, jboolean includeLocallyDisabled', 'jint maxEntries')
sub(ugc, 'obj_files, maxEntries, includeLocallyDisabled, files', 'obj_files, maxEntries, files')
sub(ugc, 'maxEntries, includeLocallyDisabled)', 'maxEntries)')

# FAIR also reports when the full-screen text input closes.
sub('SteamUtilsCallback.h', '\tSTEAM_CALLBACK(SteamUtilsCallback, onFloatingGamepadTextInputDismissed,',
    '\tSTEAM_CALLBACK(SteamUtilsCallback, onGamepadTextInputDismissed, GamepadTextInputDismissed_t, '
    'm_CallbackGamepadTextInputDismissed);\n'
    '\tSTEAM_CALLBACK(SteamUtilsCallback, onFloatingGamepadTextInputDismissed,')
sub('SteamUtilsCallback.cpp', '\t, m_CallbackFloatingGamepadTextInputDismissed(',
    '\t, m_CallbackGamepadTextInputDismissed(this, &SteamUtilsCallback::onGamepadTextInputDismissed)\n'
    '\t, m_CallbackFloatingGamepadTextInputDismissed(')
with open(root + 'SteamUtilsCallback.cpp', 'a') as out:
    out.write('''
void SteamUtilsCallback::onGamepadTextInputDismissed(GamepadTextInputDismissed_t* callback) {
\tinvokeCallback({
\t\tcallVoidMethod(env, "onGamepadTextInputDismissed", "(Z)V", (jboolean) callback->m_bSubmitted);
\t});
}
''')

# Android's jni.h declares AttachCurrentThread(JNIEnv**); desktop headers use void**.
sub('SteamCallbackAdapter.cpp', 'm_vm->AttachCurrentThread((void**) env, NULL);',
    '#ifdef __ANDROID__\n    \tm_vm->AttachCurrentThread(env, NULL);\n#else\n'
    '    \tm_vm->AttachCurrentThread((void**) env, NULL);\n#endif')
# Missing include that desktop headers happen to pull in.
text = open(root + 'SteamUtils.cpp').read()
open(root + 'SteamUtils.cpp', 'w').write('#include <cstdio>\n' + text)

# The generated header gives these two C linkage, so it must match the new arguments.
header = 'com_codedisaster_steamworks_SteamUGCNative.h'
sub(header, '(JNIEnv *, jclass, jboolean);\n\n/*\n * Class:     com_codedisaster_steamworks_SteamUGCNative\n * Method:    getSubscribedItems',
    '(JNIEnv *, jclass);\n\n/*\n * Class:     com_codedisaster_steamworks_SteamUGCNative\n * Method:    getSubscribedItems')
sub(header, '(JNIEnv *, jclass, jlongArray, jint, jboolean);', '(JNIEnv *, jclass, jlongArray, jint);')

# FAIR keeps the older 13-argument form of this callback (upstream commit 343bfe6).
name = 'SteamUGCCallback.cpp'
text = open(root + name).read()
start = text.index('void SteamUGCCallback::onRequestUGCDetails(')
end = text.index('\n}\n', start) + 3
text = text[:start] + '''void SteamUGCCallback::onRequestUGCDetails(SteamUGCRequestUGCDetailsResult_t* callback, bool error) {
\tinvokeCallback({
\t\tcallVoidMethod(env, "onRequestUGCDetails", "(JILjava/lang/String;Ljava/lang/String;JJLjava/lang/String;ZIIJII)V",
\t\t\t(jlong) callback->m_details.m_nPublishedFileId, (jint) callback->m_details.m_eResult,
\t\t\tenv->NewStringUTF(callback->m_details.m_rgchTitle), env->NewStringUTF(callback->m_details.m_rgchDescription),
\t\t\t(jlong) callback->m_details.m_hFile, (jlong) callback->m_details.m_hPreviewFile,
\t\t\tenv->NewStringUTF(callback->m_details.m_pchFileName),
\t\t\t(jboolean) callback->m_bCachedData, (jint) callback->m_details.m_unVotesUp,
\t\t\t(jint) callback->m_details.m_unVotesDown, (jlong) callback->m_details.m_ulSteamIDOwner,
\t\t\t(jint) callback->m_details.m_rtimeCreated, (jint) callback->m_details.m_rtimeUpdated);
\t});
}
''' + text[end:]
open(root + name, 'w').write(text)

# Upstream bug: Java declares (handle, result, offset, bytesRead).
sub('SteamRemoteStorageCallback.cpp', 'callVoidMethod(env, "onFileReadAsyncComplete", "(I)V", (jint) callback->m_eResult);',
    'callVoidMethod(env, "onFileReadAsyncComplete", "(JIII)V", (jlong) callback->m_hFileReadAsync,\n'
    '            (jint) callback->m_eResult, (jint) callback->m_nOffset, (jint) callback->m_cubRead);')
