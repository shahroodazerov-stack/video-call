/* Metadata-only adapter for a disposable rooted Android emulator. Two dedicated
 * NFQUEUEs, no packet injection, inspection of application bytes or rewriting. */
#include <arpa/inet.h>
#include <errno.h>
#include <linux/netfilter.h>
#include <linux/netfilter/nfnetlink.h>
#include <linux/netfilter/nfnetlink_queue.h>
#include <linux/netlink.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int fd;
static void fail(const char *s) { perror(s); exit(2); }

static void message(int q, int type, int attr, const void *value, int size) {
    struct {
        struct nlmsghdr header;
        struct nfgenmsg gen;
        struct nlattr a;
        unsigned char data[32];
    } req = {0};
    int ack = type == NFQNL_MSG_CONFIG;
    req.header.nlmsg_len = NLMSG_ALIGN(sizeof(req.header)+sizeof(req.gen)+sizeof(req.a)+size);
    req.header.nlmsg_type = (NFNL_SUBSYS_QUEUE << 8) | type;
    req.header.nlmsg_flags = NLM_F_REQUEST | (ack ? NLM_F_ACK : 0);
    req.gen.nfgen_family = AF_UNSPEC;
    req.gen.res_id = htons(q);
    req.a.nla_type = attr;
    req.a.nla_len = sizeof(req.a)+size;
    memcpy(req.data, value, size);
    struct sockaddr_nl dest = {.nl_family=AF_NETLINK};
    if (sendto(fd, &req, req.header.nlmsg_len, 0, (void *)&dest, sizeof(dest)) < 0) fail("netlink");
    if (ack) {
        struct { struct nlmsghdr h; struct nlmsgerr err; char extra[256]; } res;
        if (recv(fd, &res, sizeof(res), 0) < (int)(sizeof(res.h)+sizeof(res.err)) ||
            res.h.nlmsg_type != NLMSG_ERROR) fail("config reply");
        if (res.err.error) { errno = -res.err.error; fail("queue configuration"); }
    }
}

/* Ephemeral ordinals for IPv4 gateway TCP on the isolated single-client path.
 * A repeated range is a diagnostic hint. Resegmentation and port reuse make
 * this unsuitable for deduplication or for awarding successful delivery. */
static unsigned int flows[65536], next_flow, next_range;
static struct {
    unsigned int flow, queue, sequence, size, ordinal;
} recent[256];

static void classify_tcp(const unsigned char *tcp, unsigned int bytes, unsigned int queue,
                         unsigned int *flow, unsigned int *kind, unsigned int *range) {
    unsigned int hdr = (tcp[12] >> 4) * 4;
    if (hdr < 20 || bytes < hdr) return;
    int i = queue == 320 ? 0 : 2;
    unsigned int port = tcp[i]*256 + tcp[i+1];
    if (!flows[port]) flows[port] = ++next_flow;
    *flow = flows[port];
    if (tcp[13] & 2) { *kind = 1; return; }
    if (tcp[13] & 4) { *kind = 2; return; }
    if (tcp[13] & 1) { *kind = 3; return; }
    if (bytes == hdr) { *kind = 4; return; }
    *kind = 5;
    unsigned int seq;
    memcpy(&seq, tcp + 4, sizeof(seq));
    unsigned int slot = (ntohl(seq) ^ (*flow * 31u) ^ queue) % 256;
    if (recent[slot].flow != *flow || recent[slot].queue != queue ||
        recent[slot].sequence != seq || recent[slot].size != bytes - hdr) {
        recent[slot].flow = *flow;
        recent[slot].queue = queue;
        recent[slot].sequence = seq;
        recent[slot].size = bytes - hdr;
        recent[slot].ordinal = ++next_range;
    }
    *range = recent[slot].ordinal;
}

static void packet(void) {
    static unsigned char buf[8192];
    int n = recv(fd, buf, sizeof(buf), 0);
    if (n <= 0) fail("receive");
    for (struct nlmsghdr *h=(void *)buf; NLMSG_OK(h,n); h=NLMSG_NEXT(h,n)) {
        if (h->nlmsg_type == NLMSG_ERROR && h->nlmsg_len >= NLMSG_LENGTH(sizeof(struct nlmsgerr))) {
            const struct nlmsgerr *err=NLMSG_DATA(h);
            if (!err->error) continue;
            errno = -err->error;
            fail("kernel rejected queue verdict");
        }
        if (h->nlmsg_type != ((NFNL_SUBSYS_QUEUE << 8) | NFQNL_MSG_PACKET)) fail("unexpected event");
        struct nfgenmsg *g = NLMSG_DATA(h);
        int left = (int)h->nlmsg_len - NLMSG_LENGTH(sizeof(*g));
        unsigned int id=0, len=0, flow=0, kind=0, range=0;
        int found=0, category=0;
        for (unsigned char *p=(void *)(g+1); left >= (int)sizeof(struct nlattr);) {
            struct nlattr *a=(void *)p;
            if (a->nla_len < sizeof(*a) || a->nla_len > left) fail("bad attribute");
            unsigned char *v=(void *)(a+1);
            int size=a->nla_len-sizeof(*a);
            if (a->nla_type==NFQA_PACKET_HDR && size>=4) {
                memcpy(&id,v,4); found=1;
            } else if (a->nla_type==NFQA_PAYLOAD && size>=20) {
                if (v[0]>>4==4) {
                    len=v[2]*256+v[3];
                    int off=(v[0]&15)*4;
                    if (off>=20 && off+4<=size && (v[9]==6 || v[9]==17)) {
                        int src=v[off]*256+v[off+1], dst=v[off+2]*256+v[off+3];
                        if (src==53 || dst==53) category=1;
                        else if (src==8443 || dst==8443) category=v[9]==6 ? 2 : 3;
                        if (category==2 && off+20<=size && off+20<=(int)len && !(v[6]&63) && !v[7])
                            classify_tcp(v+off,len-off,ntohs(g->res_id),&flow,&kind,&range);
                    }
                }
                if (v[0]>>4==6 && size>=40) len=40+v[4]*256+v[5];
            }
            left-=NLA_ALIGN(a->nla_len);
            p+=NLA_ALIGN(a->nla_len);
        }
        if (!found || len<20 || len>1500) fail("invalid IP length or offload");
        printf("%u %u %u %d %u %u %u\n",ntohs(g->res_id),ntohl(id),len,category,flow,kind,range);
    }
}

int main(void) {
    setbuf(stdout,NULL);
    setbuf(stdin,NULL);
    fd=socket(AF_NETLINK,SOCK_RAW,NETLINK_NETFILTER);
    if (fd<0) fail("NFQUEUE unavailable");
    for (int q=320; q<=321; ++q) {
        struct nfqnl_msg_config_cmd cmd={.command=NFQNL_CFG_CMD_BIND};
        message(q,NFQNL_MSG_CONFIG,NFQA_CFG_CMD,&cmd,sizeof(cmd));
        struct nfqnl_msg_config_params params={.copy_range=htonl(40),.copy_mode=NFQNL_COPY_PACKET};
        message(q,NFQNL_MSG_CONFIG,NFQA_CFG_PARAMS,&params,sizeof(params));
    }
    puts("READY");
    struct pollfd fds[]={{fd,POLLIN,0},{0,POLLIN,0}};
    while (poll(fds,2,-1)>0) {
        if (fds[1].revents) {
            unsigned int q,id,accept;
            char line[80];
            if (!fgets(line,sizeof(line),stdin)) return 0;
            if (sscanf(line,"%u %u %u",&q,&id,&accept)!=3 || q<320 || q>321 || accept>1) return 2;
            struct nfqnl_msg_verdict_hdr v={.verdict=htonl(accept ? NF_ACCEPT : NF_DROP),.id=htonl(id)};
            message(q,NFQNL_MSG_VERDICT,NFQA_VERDICT_HDR,&v,sizeof(v));
        }
        if (fds[0].revents) packet();
    }
    return 2;
}
