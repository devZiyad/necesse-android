// Hosts Valve's Android steamclient in this process. Optional stdin line: <refresh token> <account> <steamid64>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <typeinfo>
#include <unistd.h>

// Method positions, specific to the pinned package in login-test.py
enum { ENGINE_RUNFRAME = 19, ENGINE_GETICLIENTUSER = 8, USER_LOGON = 1, USER_BISSUBSCRIBEDAPP = 182, USER_SETLOGINTOKEN = 56 };
struct Callback { int user, id; uint8_t *data; int size; };

static void *engine;
static int pipe_;
static bool (*getCallback)(int, Callback *);
static void (*freeCallback)(int);
template <class F> static F method(void *obj, int i) { return (F)(*(void ***)obj)[i]; }

static void *pump(void *) {
    for (;;) {
        method<void (*)(void *)>(engine, ENGINE_RUNFRAME)(engine);
        Callback c;
        while (getCallback(pipe_, &c)) {
            if (c.id >= 101 && c.id <= 103) printf("callback %d result=%d\n", c.id, c.size >= 4 ? *(int *)c.data : 0);
            freeCallback(pipe_);
        }
        usleep(15000);
    }
}

int main() {
    setvbuf(stdout, NULL, _IONBF, 0);
    static char token[4096], account[256];
    unsigned long long steamid = 0;
    bool login = scanf("%4095s %255s %llu", token, account, &steamid) == 3;

    void *c = dlopen("libsteamclient.so", RTLD_NOW | RTLD_GLOBAL);
    if (!c) { printf("%s\n", dlerror()); return 1; }
    auto createUser = (int (*)(int *))dlsym(c, "Steam_CreateGlobalUser");
    auto createPipe = (int (*)())dlsym(c, "Steam_CreateSteamPipe");
    auto connectUser = (int (*)(int))dlsym(c, "Steam_ConnectToGlobalUser");
    auto releasePipe = (bool (*)(int))dlsym(c, "Steam_BReleaseSteamPipe");
    auto loggedOn = (bool (*)(int, int))dlsym(c, "Steam_BLoggedOn");
    auto iface = (void *(*)(const char *, int *))dlsym(c, "CreateInterface");
    getCallback = (bool (*)(int, Callback *))dlsym(c, "Steam_BGetCallback");
    freeCallback = (void (*)(int))dlsym(c, "Steam_FreeLastCallback");
    engine = iface("CLIENTENGINE_INTERFACE_VERSION005", NULL);

    // libsteam_api.so only finds its user if the game's pipe number equals the user number (1).
    // So hold the user on a second pipe and give pipe 1 back for the game to take.
    int first = 0, user = createUser(&first);
    pipe_ = createPipe();
    int held = connectUser(pipe_);
    releasePipe(first);
    printf("user=%d pipe=%d held=%d\n", user, pipe_, held);
    if (!engine || held != user) _exit(1);
    pthread_t t;
    pthread_create(&t, NULL, pump, NULL);

    void *clientUser = method<void *(*)(void *, int, int)>(engine, ENGINE_GETICLIENTUSER)(engine, user, pipe_);
    const char *name = clientUser ? ((const std::type_info *)(*(void ***)clientUser)[-1])->name() : "none";
    printf("user interface: %s\n", name);
    if (!strstr(name, "ClientUser")) _exit(1);

    if (login) {
        method<int (*)(void *, const char *, const char *)>(clientUser, USER_SETLOGINTOKEN)(clientUser, token, account);
        method<void (*)(void *, uint64_t)>(clientUser, USER_LOGON)(clientUser, steamid);
        memset(token, 0, sizeof token);
        for (int i = 0; i < 300 && !loggedOn(user, pipe_); i++) usleep(100000);
        printf("logged on: %d\n", loggedOn(user, pipe_));
        // The license list arrives a while after logon.
        bool owned = false;
        for (int i = 0; i < 60 && !owned; i++) {
            owned = method<bool (*)(void *, uint32_t)>(clientUser, USER_BISSUBSCRIBEDAPP)(clientUser, 1169040);
            if (owned) printf("license for Necesse seen after %ds\n", i);
            else sleep(1);
        }
    }

    // The client read the app ID when the host connected, before one could be allowed. Set it for the game's
    // connection; the client still checks ownership of it in ConnectToGlobalUser and refuses otherwise.
    uint32_t *appId = (uint32_t *)((char *)engine + 0x140);
    printf("engine app id before: %u\n", *appId);
    *appId = 1169040;
    setenv("SteamAppId", "1169040", 1);
    void *a = dlopen("libsteam_api.so", RTLD_NOW);
    if (!a) { printf("%s\n", dlerror()); _exit(1); }
    char msg[1024] = "";
    int r = ((int (*)(char *))dlsym(a, "SteamAPI_InitFlat"))(msg);
    printf("SteamAPI_InitFlat=%d %s\n", r, msg);
    if (r == 0) {
        void *apps = ((void *(*)())dlsym(a, "SteamAPI_SteamApps_v009"))();
        void *utils = ((void *(*)())dlsym(a, "SteamAPI_SteamUtils_v011"))();
        printf("app id: %u\n", ((uint32_t (*)(void *))dlsym(a, "SteamAPI_ISteamUtils_GetAppID"))(utils));
        printf("owns Necesse: %d\n", ((bool (*)(void *))dlsym(a, "SteamAPI_ISteamApps_BIsSubscribed"))(apps));
    }
    _exit(0);  // the client crashes in its static destructors
}
