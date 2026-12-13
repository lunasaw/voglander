#!/usr/bin/env bash
set -euo pipefail
cd /runtime
mkdir -p /runtime/extra /runtime/compile
cd /runtime/compile
jar xf /candidate.jar BOOT-INF/classes BOOT-INF/lib
javac -proc:none -cp 'BOOT-INF/classes:BOOT-INF/lib/*' -d /runtime/extra /fixtures/BusinessFixtures.java
cd /runtime
rm -rf /runtime/compile
exec java -Dloader.path=/runtime/extra -Duser.home=/runtime/home -Djava.awt.headless=true \
    -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx430m -Xss768k -XX:MaxDirectMemorySize=96m -XX:+UseSerialGC -cp /candidate.jar \
    org.springframework.boot.loader.launch.PropertiesLauncher \
    --server.port=19091 --logging.level.root=WARN --logging.config=file:/fixtures/log.xml --local.sip.client.ip=127.0.0.1 \
    --voglander.protocol-lab.push.auto=false --voglander.onvif.discovery-enabled=false \
    --voglander.vision-plugins.enabled=true --voglander.vision-plugins.site-key=vgl-qa \
    --voglander.vision-plugins.intake.enabled=false --voglander.image.enabled=true \
    --voglander.image.storage.local-root=/runtime/objects --voglander.image.storage.worker-node=business-test --voglander.task.runtime-enabled=true --voglander.task.enabled=true --voglander.task.poll-ms=300
