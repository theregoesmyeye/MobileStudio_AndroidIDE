/*
 * cwd_fix.c — zero-dependency getcwd() override
 *
 * Built with the Android NDK, but uses no bionic/liblog symbols at all.
 * -> Can also be loaded via LD_PRELOAD in a glibc-based BellSoft JDK environment.
 *
 * When the JVM's platformProperties() calls getcwd(NULL,0), it returns /tmp.
 */

/* No header includes - avoid referencing external symbols */
typedef unsigned long size_t;
typedef __PTRDIFF_TYPE__ ssize_t;

#define CWD "/tmp"
/* Static buffer: even if the JVM calls free(), glibc free() ignores a pointer outside the heap */
static char s_buf[8] = {'/','t','m','p',0,0,0,0};

__attribute__((visibility("default")))
char *getcwd(char *buf, size_t size) {
    if (!buf) return s_buf;
    if (size < 5) return (char *)0;
    buf[0]='/'; buf[1]='t'; buf[2]='m'; buf[3]='p'; buf[4]='\0';
    return buf;
}

/* bionic internal symbol */
__attribute__((visibility("default")))
char *__getcwd(char *b, size_t s) __attribute__((alias("getcwd")));

/* glibc get_current_dir_name() */
__attribute__((visibility("default")))
char *get_current_dir_name(void) { return s_buf; }