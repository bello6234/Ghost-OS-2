#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static void throw_runtime(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg);
    }
}

static char **jarray_to_cstrs(JNIEnv *env, jobjectArray arr) {
    jsize len = arr ? (*env)->GetArrayLength(env, arr) : 0;
    char **out = (char **)calloc((size_t)len + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring jstr = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        if (jstr) {
            const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
            out[i] = utf ? strdup(utf) : strdup("");
            if (utf) (*env)->ReleaseStringUTFChars(env, jstr, utf);
            (*env)->DeleteLocalRef(env, jstr);
        } else {
            out[i] = strdup("");
        }
    }
    out[len] = NULL;
    return out;
}

static void free_cstrs(char **arr) {
    if (!arr) return;
    for (int i = 0; arr[i] != NULL; i++) {
        free(arr[i]);
    }
    free(arr);
}

static void close_inherited_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    if (d) {
        int dir_fd = dirfd(d);
        struct dirent *ent;
        while ((ent = readdir(d)) != NULL) {
            int fd = atoi(ent->d_name);
            if (fd > 2 && fd != dir_fd) {
                close(fd);
            }
        }
        closedir(d);
    } else {
        long max_fd = sysconf(_SC_OPEN_MAX);
        if (max_fd < 0 || max_fd > 4096) max_fd = 1024;
        for (int fd = 3; fd < (int)max_fd; fd++) {
            close(fd);
        }
    }
}

JNIEXPORT jint JNICALL
Java_com_ghost_ghostos_runtime_PtyProcess_createSubprocess(
        JNIEnv *env,
        jclass clazz,
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processIdArray,
        jint rows,
        jint cols) {
    (void)clazz;
    if (!cmd) {
        throw_runtime(env, "cmd must not be null");
        return -1;
    }

    const char *cmd_c = (*env)->GetStringUTFChars(env, cmd, NULL);
    const char *cwd_c = cwd ? (*env)->GetStringUTFChars(env, cwd, NULL) : NULL;
    char **argv = jarray_to_cstrs(env, args);
    char **envp = jarray_to_cstrs(env, envVars);

    if (!cmd_c || !argv || !envp) {
        if (cmd_c) (*env)->ReleaseStringUTFChars(env, cmd, cmd_c);
        if (cwd_c) (*env)->ReleaseStringUTFChars(env, cwd, cwd_c);
        free_cstrs(argv);
        free_cstrs(envp);
        throw_runtime(env, "Out of memory");
        return -1;
    }

    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) {
        int err = errno;
        (*env)->ReleaseStringUTFChars(env, cmd, cmd_c);
        if (cwd_c) (*env)->ReleaseStringUTFChars(env, cwd, cwd_c);
        free_cstrs(argv);
        free_cstrs(envp);
        char buf[128];
        snprintf(buf, sizeof(buf), "open(/dev/ptmx) failed: %s", strerror(err));
        throw_runtime(env, buf);
        return -1;
    }

    char devname[64];
    if (grantpt(ptm) != 0 || unlockpt(ptm) != 0 || ptsname_r(ptm, devname, sizeof(devname)) != 0) {
        int err = errno;
        close(ptm);
        (*env)->ReleaseStringUTFChars(env, cmd, cmd_c);
        if (cwd_c) (*env)->ReleaseStringUTFChars(env, cwd, cwd_c);
        free_cstrs(argv);
        free_cstrs(envp);
        char buf[128];
        snprintf(buf, sizeof(buf), "PTY setup failed: %s", strerror(err));
        throw_runtime(env, buf);
        return -1;
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ioctl(ptm, TIOCSWINSZ, &ws);

    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tcsetattr(ptm, TCSANOW, &tios);
    }

    pid_t pid = fork();
    if (pid < 0) {
        int err = errno;
        close(ptm);
        (*env)->ReleaseStringUTFChars(env, cmd, cmd_c);
        if (cwd_c) (*env)->ReleaseStringUTFChars(env, cwd, cwd_c);
        free_cstrs(argv);
        free_cstrs(envp);
        char buf[128];
        snprintf(buf, sizeof(buf), "fork() failed: %s", strerror(err));
        throw_runtime(env, buf);
        return -1;
    }

    if (pid == 0) {
        // Child process
        sigset_t signals_to_unblock;
        sigfillset(&signals_to_unblock);
        sigprocmask(SIG_UNBLOCK, &signals_to_unblock, NULL);

        signal(SIGPIPE, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGTERM, SIG_DFL);
        signal(SIGCHLD, SIG_DFL);

        close(ptm);
        setsid();

        int pts = open(devname, O_RDWR);
        if (pts < 0) {
            _exit(126);
        }
        ioctl(pts, TIOCSCTTY, 0);

        dup2(pts, 0);
        dup2(pts, 1);
        dup2(pts, 2);
        if (pts > 2) {
            close(pts);
        }

        close_inherited_fds();

        if (cwd_c && cwd_c[0] != '\0') {
            chdir(cwd_c);
        }

        execve(cmd_c, argv, envp);
        _exit(127);
    }

    // Parent process
    (*env)->ReleaseStringUTFChars(env, cmd, cmd_c);
    if (cwd_c) (*env)->ReleaseStringUTFChars(env, cwd, cwd_c);
    free_cstrs(argv);
    free_cstrs(envp);

    if (processIdArray && (*env)->GetArrayLength(env, processIdArray) > 0) {
        jint jpid = (jint)pid;
        (*env)->SetIntArrayRegion(env, processIdArray, 0, 1, &jpid);
    }

    return (jint)ptm;
}

JNIEXPORT void JNICALL
Java_com_ghost_ghostos_runtime_PtyProcess_setPtyWindowSize(
        JNIEnv *env, jclass clazz, jint fd, jint rows, jint cols) {
    (void)env;
    (void)clazz;
    if (fd < 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ioctl((int)fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_com_ghost_ghostos_runtime_PtyProcess_waitForPid(
        JNIEnv *env, jclass clazz, jint pid) {
    (void)env;
    (void)clazz;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t)pid, &status, 0);
    } while (r < 0 && errno == EINTR);

    if (r < 0) return -1;
    if (WIFEXITED(status)) return (jint)WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return (jint)(128 + WTERMSIG(status));
    return -1;
}

JNIEXPORT void JNICALL
Java_com_ghost_ghostos_runtime_PtyProcess_killProcess(
        JNIEnv *env, jclass clazz, jint pid, jint signal) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return;
    if (kill(-(pid_t)pid, (int)signal) != 0 && errno == ESRCH) {
        kill((pid_t)pid, (int)signal);
    }
}

JNIEXPORT void JNICALL
Java_com_ghost_ghostos_runtime_PtyProcess_closeFd(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) {
        close((int)fd);
    }
}
