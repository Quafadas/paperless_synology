/* Static builds only (FRAME_STATIC=1 links with -Wl,--wrap=dlopen).
 *
 * Scala Native's runtime (nativeThreadTLS.c) looks up pthread_getattr_np by
 * dlopen("libpthread.so.0"). In a fully static binary that maps the system's
 * shared glibc next to the static one, and calling into it segfaults at startup.
 * Failing dlopen makes the runtime fall back to /proc/self/maps for the stack
 * bounds. We never load libraries at runtime ourselves.
 *
 * In dynamic builds nothing references __wrap_dlopen, so this is inert.
 */
#include <stddef.h>

void *__wrap_dlopen(const char *file, int mode) {
    (void)file;
    (void)mode;
    return NULL;
}
