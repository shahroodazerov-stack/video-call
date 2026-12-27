/* Fixed-length private emulator UDP calibration peer. No app traffic. */
#include <arpa/inet.h>
#include <stdio.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/time.h>

int main(void) {
    int fd=socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in addr={.sin_family=AF_INET,.sin_port=htons(32000)};
    struct timeval timeout={.tv_sec=60};
    char block[1172]={0};
    if (fd<0 || inet_pton(AF_INET,"10.0.2.2",&addr.sin_addr)!=1 ||
        setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof(timeout)) ||
        connect(fd,(void *)&addr,sizeof(addr)) || send(fd,"setup",5,0)!=5) return 2;
    if (getchar()!='s') return 3;
    if (send(fd,block,372,0)!=372 || send(fd,block,1172,0)!=1172) return 4;
    if (recv(fd,block,sizeof(block),0)!=372 || recv(fd,block,sizeof(block),0)!=1172) return 5;
    puts("OK");
    close(fd);
    return 0;
}
