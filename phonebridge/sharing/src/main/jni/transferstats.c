#include <jni.h>
#include <linux/tcp.h>
#include <linux/wireless.h>
#include <netinet/in.h>
#include <stddef.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

JNIEXPORT jlongArray JNICALL
Java_dev_localworkbench_phonebridge_SocketStats_tcp(JNIEnv *env, jobject self, jint fd) {
    (void)self;
    struct tcp_info info = {0};
    socklen_t size = sizeof(info);
    if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, &info, &size) != 0 ||
        size < (socklen_t)(offsetof(struct tcp_info, tcpi_total_retrans) + sizeof(info.tcpi_total_retrans)))
        return NULL;
    jlong values[] = {info.tcpi_total_retrans, info.tcpi_rtt, info.tcpi_rttvar};
    jlongArray result = (*env)->NewLongArray(env, 3);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 3, values);
    return result;
}

// Some P2P drivers expose a dBm reading for the group interface but no Android WifiInfo.
JNIEXPORT jint JNICALL
Java_dev_localworkbench_phonebridge_SocketStats_signalDbm(JNIEnv *env, jobject self, jstring iface) {
    (void)self;
    const char *name = (*env)->GetStringUTFChars(env, iface, NULL);
    if (!name) return 0;
    struct iwreq request = {0};
    struct iw_statistics stats = {0};
    size_t length = strlen(name);
    if (length < IFNAMSIZ) memcpy(request.ifr_name, name, length + 1);
    (*env)->ReleaseStringUTFChars(env, iface, name);
    if (!length || length >= IFNAMSIZ) return 0;
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 0;
    request.u.data.pointer = &stats;
    request.u.data.length = sizeof(stats);
    int status = ioctl(fd, SIOCGIWSTATS, &request);
    close(fd);
    if (status < 0 || !(stats.qual.updated & IW_QUAL_DBM) ||
        (stats.qual.updated & IW_QUAL_LEVEL_INVALID)) return 0;
    return (int)stats.qual.level - 256;
}
