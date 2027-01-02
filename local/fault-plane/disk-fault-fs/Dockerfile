FROM alpine:3.22 AS fuse_builder

RUN apk add --no-cache gcc musl-dev fuse3-dev fuse3-static

WORKDIR /build
COPY disk-fault-fs.c .
RUN gcc -O2 -Wall -Wextra -pthread -static disk-fault-fs.c -o /disk-fault-fs -lfuse3 -lpthread

FROM gcc:14-bookworm AS clock_builder

WORKDIR /build
COPY libclockskew.c .
RUN gcc -O2 -Wall -Wextra -shared -fPIC libclockskew.c -o /libclockskew.so -ldl -lpthread

FROM alpine:3.22

COPY --from=fuse_builder /disk-fault-fs /opt/fault-tools/disk-fault-fs
COPY --from=clock_builder /libclockskew.so /opt/fault-tools/libclockskew.so
COPY entrypoint.sh /opt/fault-tools/disk-fault-entrypoint
COPY disk-fault-ctl.sh /opt/fault-tools/disk-fault-ctl
COPY clock-skew-ctl.sh /opt/fault-tools/clock-skew-ctl
RUN chmod +x /opt/fault-tools/disk-fault-fs /opt/fault-tools/disk-fault-entrypoint /opt/fault-tools/disk-fault-ctl /opt/fault-tools/clock-skew-ctl

CMD ["sh", "-c", "cp -a /opt/fault-tools/. /target/"]
