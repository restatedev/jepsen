FROM docker:cli AS dockercli

FROM clojure:temurin-21-lein-2.11.2

# Provides a multi-arch Linux docker CLI (works on both Linux and Apple Silicon/Intel macOS
# Docker VMs without bind-mounting a host Mach-O binary or calling apt-get over port 80).
COPY --from=dockercli /usr/local/bin/docker /usr/local/bin/docker
