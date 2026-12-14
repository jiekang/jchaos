#!/bin/bash

S=$(mktemp -d /tmp/jchaos-stage.XXXXXX); chmod 755 $S
cp -a daemon/target/quarkus-app $S/app
cp -a proxy/allowed-hosts.txt systemd/jchaosd.service systemd/jchaos-proxy.service $S/
podman save -o $S/agent.tar localhost/jchaos-agent:2.1.0-20261210.1
podman save -o $S/proxy.tar localhost/jchaos-proxy:1
cp ~/.config/jchaos/jchaos.env $S/jchaos.env          # holds BOB_API_KEY
chmod -R a+rX $S; chmod 644 $S/jchaos.env; echo $S
