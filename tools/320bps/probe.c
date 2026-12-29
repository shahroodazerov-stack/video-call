/* Bidirectional, kernel-level timing control. No network outside the disposable emulator. */
#include <arpa/inet.h>
#include <stdio.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/time.h>

static struct sockaddr_in endpoint(int port) {
    struct sockaddr_in addr={.sin_family=AF_INET,.sin_port=htons(port)};
    addr.sin_addr.s_addr=htonl(INADDR_LOOPBACK);
    return addr;
}

int main(void) {
    int fd[2];
    struct timeval timeout={.tv_sec=55};
    char data[1200]={0};
    for(int i=0;i<2;i++) {
        struct sockaddr_in local=endpoint(32000+i);
        fd[i]=socket(AF_INET, SOCK_DGRAM, 0);
        if (fd[i]<0 || setsockopt(fd[i],SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof(timeout)) ||
            bind(fd[i],(struct sockaddr *)&local,sizeof(local))) { perror("bind"); return 2; }
    }
    for(int i=0;i<2;i++) {
        struct sockaddr_in remote=endpoint(32001-i);
        if(connect(fd[i],(struct sockaddr *)&remote,sizeof(remote)) ||
           send(fd[i],data,372,0)!=372 || send(fd[i],data,1172,0)!=1172) { perror("send"); return 3; }
    }
    for(int i=0;i<2;i++) {
        if(recv(fd[i],data,sizeof(data),0)!=372 || recv(fd[i],data,sizeof(data),0)!=1172) {
            perror("receive"); return 4;
        }
        close(fd[i]);
    }
    puts("OK");
    return 0;
}
