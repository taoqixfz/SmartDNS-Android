/*
 * Android(bionic) 与 glibc 的少量差异补齐。
 *
 * 只在编译内核时通过 -include 强制包含，不修改上游任何源文件；
 * 内容是纯宏/头文件，不改变行为，只补 bionic 的声明空缺。
 */
#ifndef SMARTDNS_ANDROID_COMPAT_H
#define SMARTDNS_ANDROID_COMPAT_H

#include <arpa/inet.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <sys/types.h>

/* bionic 的 <netinet/in.h> 不提供 IPPROTO_ICMP / IPPROTO_ICMPV6 */
#ifndef IPPROTO_ICMP
#define IPPROTO_ICMP 1
#endif
#ifndef IPPROTO_ICMPV6
#define IPPROTO_ICMPV6 58
#endif

/* bionic 没有 <execinfo.h>，smartdns 用 unwind.h 做回溯，这里让相关探测直接失败 */
#if defined(__ANDROID__)
#undef HAVE_EXECINFO
#endif

#endif /* SMARTDNS_ANDROID_COMPAT_H */