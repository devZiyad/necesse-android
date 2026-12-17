/*
 * Mesa's Android build links against the platform-private libcutils.so, which apps
 * may not load. These are the only symbols it needs.
 */
#include <stdint.h>
#include <string.h>
#include <sys/system_properties.h>

__attribute__((visibility("default")))
int property_get(const char *key, char *value, const char *default_value) {
    int length = __system_property_get(key, value);
    if (length > 0) return length;
    if (!default_value) {
        value[0] = '\0';
        return 0;
    }
    strncpy(value, default_value, PROP_VALUE_MAX - 1);
    value[PROP_VALUE_MAX - 1] = '\0';
    return (int) strlen(value);
}

__attribute__((visibility("default"))) uint64_t atrace_get_enabled_tags(void) { return 0; }
__attribute__((visibility("default"))) void atrace_begin_body(const char *name) { (void) name; }
__attribute__((visibility("default"))) void atrace_end_body(void) {}
