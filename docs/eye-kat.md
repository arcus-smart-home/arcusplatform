# How to use eye-kat

First, ensure that kafka.eyeris is in /etc/hosts.

`./gradlew :tools:eye-kat:installDist`

`./tools/eye-kat/build/install/eye-kat/bin/eye-kat -t platform`

You should then see messages from the platform topic
