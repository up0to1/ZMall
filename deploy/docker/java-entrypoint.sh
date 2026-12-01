#!/bin/sh
set -eu
export SPRING_APPLICATION_JSON="$(cat /run/config/java-config.json)"
exec java -jar /app/app.jar
