#!/bin/bash
set -euo pipefail
cd /runtime
mkdir /runtime/{compile,extra}
cd compile
jar xf /candidate.jar BOOT-INF/classes BOOT-INF/lib
javac -proc:none -cp 'BOOT-INF/classes:BOOT-INF/lib/*' -d /runtime/extra /fixed/ScenarioSeed.java
cd /runtime
exec java -Dloader.path=/runtime/extra -Duser.home=/runtime/home -Djava.awt.headless=true \
 -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx430m -Xss768k -XX:MaxDirectMemorySize=96m -XX:+UseSerialGC -cp /candidate.jar \
 org.springframework.boot.loader.launch.PropertiesLauncher \
 --server.port=19091 --server.address=127.0.0.1 --local.sip.client.ip=127.0.0.1 --local.sip.enable=false --local.sip.server.enabled=false --local.sip.client.enabled=false --sip.enable=false \
 --voglander.protocol-lab.push.auto=false --voglander.onvif.discovery-enabled=false --logging.level.root=WARN --logging.config=file:/fixed/log.xml \
 --spring.datasource.dynamic.datasource.master.url='jdbc:sqlite:/runtime/qa.db?busy_timeout=10000&transaction_mode=IMMEDIATE' \
 --voglander.task.enabled=true --voglander.task.runtime-enabled=false --voglander.vision.enabled=true --voglander.vision.fixture-tasks-enabled=true \
 --voglander.vision.plugins.task-planning-enabled=false --voglander.vision.plugins.event-read-enabled=false --voglander.vision.plugins.evidence-read-enabled=false
