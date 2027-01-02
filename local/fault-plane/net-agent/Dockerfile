FROM alpine:3.22

RUN apk add --no-cache iproute2 iptables

COPY net-fault.sh /usr/local/bin/net-fault
RUN chmod +x /usr/local/bin/net-fault

ENTRYPOINT ["/bin/sh", "-c", "trap 'exit 0' TERM INT; while :; do sleep 3600 & wait $!; done"]
