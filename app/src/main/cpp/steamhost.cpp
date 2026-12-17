/* Hosts Valve's Android steamclient inside the game process, so the game's libsteam_api.so has a
 * signed-in user to connect to. Valve's library does the login and the ownership check.
 * The method positions and field offset below are specific to the build pinned in tools/fetch-deps.sh. */
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <typeinfo>
#include <unistd.h>

#include <memory>
#include <set>
#include <string>
#include <vector>

#include <steam/steam_api.h> /* types only; the functions are looked up at run time */

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "SteamHost", __VA_ARGS__)

namespace {
constexpr int ENGINE_GETICLIENTUSER = 8, ENGINE_GETICLIENTFRIENDS = 13, ENGINE_RUNFRAME = 19;
constexpr int FRIENDS_GETPERSONASTATE = 4, FRIENDS_SETPERSONASTATE = 5, PERSONA_ONLINE = 1;
constexpr int USER_LOGON = 1, USER_SETLOGINTOKEN = 56, USER_BISSUBSCRIBEDAPP = 182;
constexpr int ENGINE_APP_ID_OFFSET = 0x140;
constexpr uint32_t APP_ID = 1169040;
constexpr int CONNECT_FAILURE = 102;

struct Callback { int user, id; uint8_t *data; int size; };

void *engine;
int hostPipe;
volatile int connectFailure;
bool (*getCallback)(int, Callback *);
void (*freeCallback)(int);

template <class F> F method(void *object, int index) { return reinterpret_cast<F>((*static_cast<void ***>(object))[index]); }

void *pump(void *) {
    for (;;) {
        method<void (*)(void *)>(engine, ENGINE_RUNFRAME)(engine);
        Callback c;
        while (getCallback(hostPipe, &c)) {
            if (c.id == CONNECT_FAILURE && c.size >= 4) memcpy((void *) &connectFailure, c.data, 4);
            freeCallback(hostPipe);
        }
        usleep(15000);
    }
    return nullptr;
}

template <class F> bool find(void *library, const char *name, F &out) {
    out = reinterpret_cast<F>(dlsym(library, name));
    return out != nullptr;
}

/* Returns an empty string on success, otherwise what went wrong. */
const char *start(const char *token, const char *account, uint64_t steamId, bool online) {
    static char error[256];
    void *client = dlopen("libsteamclient.so", RTLD_NOW | RTLD_GLOBAL);
    if (!client) {
        snprintf(error, sizeof error, "cannot load the Steam client: %s", dlerror());
        return error;
    }
    int (*createUser)(int *);
    int (*createPipe)();
    int (*connectUser)(int);
    bool (*releasePipe)(int);
    bool (*loggedOn)(int, int);
    void *(*createInterface)(const char *, int *);
    if (!find(client, "Steam_CreateGlobalUser", createUser) || !find(client, "Steam_CreateSteamPipe", createPipe)
            || !find(client, "Steam_ConnectToGlobalUser", connectUser)
            || !find(client, "Steam_BReleaseSteamPipe", releasePipe) || !find(client, "Steam_BLoggedOn", loggedOn)
            || !find(client, "CreateInterface", createInterface)
            || !find(client, "Steam_BGetCallback", getCallback) || !find(client, "Steam_FreeLastCallback", freeCallback))
        return "the Steam client is missing a function";
    engine = createInterface("CLIENTENGINE_INTERFACE_VERSION005", nullptr);
    if (!engine) return "the Steam client has no engine interface";

    /* libsteam_api.so only finds its user if the game's pipe number equals the user number (1),
     * so hold the user on a second pipe and leave pipe 1 free for the game. */
    int firstPipe = 0, user = createUser(&firstPipe);
    hostPipe = createPipe();
    if (!user || connectUser(hostPipe) != user) return "could not create the Steam user";
    releasePipe(firstPipe);
    pthread_t thread;
    if (pthread_create(&thread, nullptr, pump, nullptr)) return "could not start the Steam thread";

    void *clientUser = method<void *(*)(void *, int, int)>(engine, ENGINE_GETICLIENTUSER)(engine, user, hostPipe);
    if (!clientUser || !strstr(((const std::type_info *) (*static_cast<void ***>(clientUser))[-1])->name(), "ClientUser"))
        return "the Steam client library is not the supported build";

    method<int (*)(void *, const char *, const char *)>(clientUser, USER_SETLOGINTOKEN)(clientUser, token, account);
    method<void (*)(void *, uint64_t)>(clientUser, USER_LOGON)(clientUser, steamId);
    for (int i = 0; i < 300 && !loggedOn(user, hostPipe) && !connectFailure; i++) usleep(100000);
    if (!loggedOn(user, hostPipe)) {
        snprintf(error, sizeof error, "could not log on to Steam (result %d). Check the connection, "
                "or sign out and in again.", connectFailure);
        return error;
    }
    LOG("logged on");

    /* The license list arrives a while after logon. */
    auto subscribed = method<bool (*)(void *, uint32_t)>(clientUser, USER_BISSUBSCRIBEDAPP);
    int waited = 0;
    while (!subscribed(clientUser, APP_ID)) {
        if (++waited > 60) return "Steam does not show Necesse on this account";
        sleep(1);
    }
    LOG("license seen after %ds", waited);

    /* The engine read the app ID when the host connected, before one could be allowed. Set it for the
     * game's connection; the client still checks ownership in ConnectToGlobalUser. */
    *reinterpret_cast<uint32_t *>(static_cast<char *>(engine) + ENGINE_APP_ID_OFFSET) = APP_ID;
    setenv("SteamAppId", "1169040", 1);

    /* A fresh client is offline to friends until told otherwise. */
    if (!online) return "";
    void *friends = method<void *(*)(void *, int, int)>(engine, ENGINE_GETICLIENTFRIENDS)(engine, user, hostPipe);
    if (friends && strstr(((const std::type_info *) (*static_cast<void ***>(friends))[-1])->name(), "ClientFriends")) {
        method<void (*)(void *, int)>(friends, FRIENDS_SETPERSONASTATE)(friends, PERSONA_ONLINE);
        sleep(2);
        LOG("persona state %d", method<int (*)(void *)>(friends, FRIENDS_GETPERSONASTATE)(friends));
    } else {
        LOG("no friends interface; friends will see this account as offline");
    }
    return "";
}

/* Workshop mods, through the Steam API the game itself uses to find them. */
struct Workshop {
    void *ugc = nullptr;
    void (*runCallbacks)() = nullptr;
    uint32_t (*count)(void *, bool) = nullptr;
    uint32_t (*list)(void *, uint64_t *, uint32_t, bool) = nullptr;
    uint32_t (*state)(void *, uint64_t) = nullptr;
    bool (*download)(void *, uint64_t, bool) = nullptr;
    bool (*progress)(void *, uint64_t, uint64_t *, uint64_t *) = nullptr;
    bool (*installed)(void *, uint64_t, uint64_t *, char *, uint32_t, uint32_t *) = nullptr;
    void *utils = nullptr;
    UGCQueryHandle_t (*createUserQuery)(void *, AccountID_t, EUserUGCList, EUGCMatchingUGCType, EUserUGCListSortOrder, AppId_t, AppId_t, uint32_t) = nullptr;
    UGCQueryHandle_t (*createQuery)(void *, EUGCQuery, EUGCMatchingUGCType, AppId_t, AppId_t, uint32_t) = nullptr;
    bool (*setSearchText)(void *, UGCQueryHandle_t, const char *) = nullptr;
    SteamAPICall_t (*sendQuery)(void *, UGCQueryHandle_t) = nullptr;
    bool (*callCompleted)(void *, SteamAPICall_t, bool *) = nullptr;
    bool (*callResult)(void *, SteamAPICall_t, void *, int, int, bool *) = nullptr;
    bool (*queryResult)(void *, UGCQueryHandle_t, uint32_t, SteamUGCDetails_t *) = nullptr;
    bool (*queryStatistic)(void *, UGCQueryHandle_t, uint32_t, EItemStatistic, uint64_t *) = nullptr;
    bool (*releaseQuery)(void *, UGCQueryHandle_t) = nullptr;
    SteamAPICall_t (*subscribe)(void *, uint64_t) = nullptr;
    SteamAPICall_t (*unsubscribe)(void *, uint64_t) = nullptr;
    std::set<uint64_t> requested;
} workshop;

constexpr uint32_t ITEM_INSTALLED = 4, ITEM_NEEDS_UPDATE = 8, ITEM_DOWNLOADING = 16, ITEM_PENDING = 32;

const char *openWorkshop() {
    void *api = dlopen("libsteam_api.so", RTLD_NOW);
    if (!api) return "cannot load the Steam API";
    int (*init)(char *);
    void *(*ugc)();
    if (!find(api, "SteamAPI_InitFlat", init) || !find(api, "SteamAPI_SteamUGC_v021", ugc)
            || !find(api, "SteamAPI_RunCallbacks", workshop.runCallbacks)
            || !find(api, "SteamAPI_ISteamUGC_GetNumSubscribedItems", workshop.count)
            || !find(api, "SteamAPI_ISteamUGC_GetSubscribedItems", workshop.list)
            || !find(api, "SteamAPI_ISteamUGC_GetItemState", workshop.state)
            || !find(api, "SteamAPI_ISteamUGC_DownloadItem", workshop.download)
            || !find(api, "SteamAPI_ISteamUGC_GetItemDownloadInfo", workshop.progress)
            || !find(api, "SteamAPI_ISteamUGC_GetItemInstallInfo", workshop.installed))
        return "the Steam API is missing a function";
    void *(*utils)();
    if (!find(api, "SteamAPI_SteamUtils_v011", utils)
            || !find(api, "SteamAPI_ISteamUtils_IsAPICallCompleted", workshop.callCompleted)
            || !find(api, "SteamAPI_ISteamUtils_GetAPICallResult", workshop.callResult)
            || !find(api, "SteamAPI_ISteamUGC_CreateQueryAllUGCRequestPage", workshop.createQuery)
            || !find(api, "SteamAPI_ISteamUGC_CreateQueryUserUGCRequest", workshop.createUserQuery)
            || !find(api, "SteamAPI_ISteamUGC_SetSearchText", workshop.setSearchText)
            || !find(api, "SteamAPI_ISteamUGC_SendQueryUGCRequest", workshop.sendQuery)
            || !find(api, "SteamAPI_ISteamUGC_GetQueryUGCResult", workshop.queryResult)
            || !find(api, "SteamAPI_ISteamUGC_GetQueryUGCStatistic", workshop.queryStatistic)
            || !find(api, "SteamAPI_ISteamUGC_ReleaseQueryUGCRequest", workshop.releaseQuery)
            || !find(api, "SteamAPI_ISteamUGC_SubscribeItem", workshop.subscribe)
            || !find(api, "SteamAPI_ISteamUGC_UnsubscribeItem", workshop.unsubscribe))
        return "the Steam API is missing a function";
    static char message[1024];
    if (init(message)) return message;
    workshop.ugc = ugc();
    workshop.utils = utils();
    return "";
}

/* One line per item: id, subscribed, subscribers, title. False if Steam did not answer. */
bool searchWorkshop(const char *text, uint32_t subscribedOf, std::string &out) {
    /* A nonzero account asks for that account's own subscriptions instead of a search. */
    UGCQueryHandle_t query = subscribedOf
            ? workshop.createUserQuery(workshop.ugc, subscribedOf, k_EUserUGCList_Subscribed,
                    k_EUGCMatchingUGCType_Items_ReadyToUse, k_EUserUGCListSortOrder_SubscriptionDateDesc,
                    APP_ID, APP_ID, 1)
            : workshop.createQuery(workshop.ugc,
                    *text ? k_EUGCQuery_RankedByTextSearch : k_EUGCQuery_RankedByTotalUniqueSubscriptions,
                    k_EUGCMatchingUGCType_Items_ReadyToUse, APP_ID, APP_ID, 1);
    if (*text && !subscribedOf) workshop.setSearchText(workshop.ugc, query, text);
    SteamAPICall_t call = workshop.sendQuery(workshop.ugc, query);
    bool failed = false, done = false;
    for (int i = 0; i < 300 && !(done = workshop.callCompleted(workshop.utils, call, &failed)); i++) usleep(100000);
    std::unique_ptr<SteamUGCQueryCompleted_t> result(new SteamUGCQueryCompleted_t());
    bool ok = done && workshop.callResult(workshop.utils, call, result.get(), sizeof *result,
            SteamUGCQueryCompleted_t::k_iCallback, &failed) && !failed && result->m_eResult == k_EResultOK;
    std::unique_ptr<SteamUGCDetails_t> item(new SteamUGCDetails_t());
    for (uint32_t i = 0; ok && i < result->m_unNumResultsReturned; i++) {
        if (!workshop.queryResult(workshop.ugc, query, i, item.get()) || item->m_eResult != k_EResultOK) continue;
        uint64_t subscribers = 0;
        workshop.queryStatistic(workshop.ugc, query, i, k_EItemStatistic_NumSubscriptions, &subscribers);
        std::string title = item->m_rgchTitle;
        for (char &c : title)
            if (c == '\t' || c == '\n') c = ' ';
        out += std::to_string(item->m_nPublishedFileId) + '\t'
                + ((workshop.state(workshop.ugc, item->m_nPublishedFileId) & k_EItemStateSubscribed) ? "1\t" : "0\t")
                + std::to_string(subscribers) + '\t' + title + '\n';
    }
    LOG("workshop search: ok=%d, %zu bytes", ok, out.size());
    workshop.releaseQuery(workshop.ugc, query);
    return ok;
}

/* One look at the subscribed items, starting any download not yet asked for. */
void checkWorkshop(int &total, int &ready, uint64_t &done, uint64_t &size) {
    workshop.runCallbacks();
    std::vector<uint64_t> items(workshop.count(workshop.ugc, false));
    items.resize(workshop.list(workshop.ugc, items.data(), items.size(), false));
    total = items.size();
    ready = 0;
    done = size = 0;
    for (uint64_t item : items) {
        uint32_t state = workshop.state(workshop.ugc, item);
        if ((state & ITEM_INSTALLED) && !(state & (ITEM_NEEDS_UPDATE | ITEM_DOWNLOADING | ITEM_PENDING))) {
            ready++;
            continue;
        }
        uint64_t got = 0, all = 0;
        if (workshop.progress(workshop.ugc, item, &got, &all)) {
            done += got;
            size += all;
        }
        if (workshop.requested.insert(item).second)
            LOG("mod %llu state %u, download asked: %d", (unsigned long long) item, state,
                workshop.download(workshop.ugc, item, true));
    }
}
}

extern "C" JNIEXPORT jstring JNICALL Java_com_devziyad_necesse_SteamHost_openWorkshop(JNIEnv *env, jclass) {
    return env->NewStringUTF(openWorkshop());
}

/* The client reads installed mods from disk only once something asks for them, and the game asks once,
 * at once. So ask first, wait, and close the API again for the game to open. */
extern "C" JNIEXPORT void JNICALL Java_com_devziyad_necesse_SteamHost_prepareWorkshop(JNIEnv *, jclass) {
    const char *error = openWorkshop();
    void (*shutdown)();
    if (*error || !find(dlopen("libsteam_api.so", RTLD_NOW), "SteamAPI_Shutdown", shutdown)) {
        LOG("mods not checked: %s", error);
        return;
    }
    int total = 0, ready = 0;
    uint64_t done = 0, size = 0;
    for (int i = 0; i < 300; i++) {
        checkWorkshop(total, ready, done, size);
        if (ready == total) break;
        usleep(100000);
    }
    LOG("mods: %d of %d ready", ready, total);
    shutdown();
    workshop.requested.clear();
}

/* UTF-8 bytes rather than a String: titles can hold characters NewStringUTF rejects. Null if it failed. */
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_devziyad_necesse_SteamHost_searchWorkshop(
        JNIEnv *env, jclass, jstring text, jlong subscribedOf) {
    const char *chars = env->GetStringUTFChars(text, nullptr);
    std::string out;
    bool ok = searchWorkshop(chars, static_cast<uint32_t>(subscribedOf), out);
    env->ReleaseStringUTFChars(text, chars);
    if (!ok) return nullptr;
    jbyteArray bytes = env->NewByteArray(out.size());
    env->SetByteArrayRegion(bytes, 0, out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL Java_com_devziyad_necesse_SteamHost_setSubscribed(
        JNIEnv *, jclass, jlong item, jboolean subscribed) {
    if (subscribed) {
        workshop.subscribe(workshop.ugc, item);
    } else {
        workshop.unsubscribe(workshop.ugc, item);
        workshop.requested.erase(item);
    }
}

/* {subscribed, ready, bytes downloaded, bytes to download} */
extern "C" JNIEXPORT jlongArray JNICALL Java_com_devziyad_necesse_SteamHost_checkWorkshop(JNIEnv *env, jclass) {
    int total = 0, ready = 0;
    uint64_t done = 0, size = 0;
    checkWorkshop(total, ready, done, size);
    jlong values[] = {total, ready, (jlong) done, (jlong) size};
    jlongArray result = env->NewLongArray(4);
    env->SetLongArrayRegion(result, 0, 4, values);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_devziyad_necesse_SteamHost_start(
        JNIEnv *env, jclass, jstring token, jstring account, jlong steamId, jstring home, jstring certificates,
        jboolean online) {
    const char *tokenChars = env->GetStringUTFChars(token, nullptr);
    const char *accountChars = env->GetStringUTFChars(account, nullptr);
    const char *homeChars = env->GetStringUTFChars(home, nullptr);
    const char *certificateChars = env->GetStringUTFChars(certificates, nullptr);
    /* The client keeps its files under HOME; the game's own HOME is set later, when Java starts. */
    setenv("HOME", homeChars, 1);
    setenv("STEAM_SSL_CERT_FILE", certificateChars, 1);
    const char *result = start(tokenChars, accountChars, static_cast<uint64_t>(steamId), online);
    env->ReleaseStringUTFChars(token, tokenChars);
    env->ReleaseStringUTFChars(account, accountChars);
    env->ReleaseStringUTFChars(home, homeChars);
    env->ReleaseStringUTFChars(certificates, certificateChars);
    LOG("start: %s", *result ? result : "ok");
    return env->NewStringUTF(result);
}
