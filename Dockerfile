# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Sūci Server as a container: the jar the Maven build made (java/suci-app/target), nothing else. Build the jar first:
#   (cd java && ./mvnw -B install) && docker build --build-context models=../suci-models -t suci-server .
# Settings come as in any install: SUCI_* variables, or settings files mounted and named in SUCI_SETTINGS_FILES (full paths).
FROM eclipse-temurin:25-jre
RUN useradd --system --uid 19490 --home-dir /opt/suci suci && mkdir -p /opt/suci /var/lib/suci/lake /var/lib/suci/keys && chown -R suci /opt/suci /var/lib/suci
COPY --chown=suci java/suci-app/target/suci-app-*.jar /opt/suci/suci-app.jar
# the default embedding model (S11), in its pieces beside the jar, from the suci-models checkout given as a second build context:
#   docker build --build-context models=../suci-models -t suci-server .
# The server joins them into /opt/suci/cache on first start (mount a volume there to keep the joined file across restarts).
COPY --chown=suci --from=models multilingual-e5-small /opt/suci/models/multilingual-e5-small
# the bundled language model (S13) and llama-server for Linux; joined into /opt/suci/cache/models and unpacked into /opt/suci/cache/runtime at its
# first call (2.5 GB more in the image; about 4.2 GB of free memory to start it). Without them the server runs with Tier 3 off.
COPY --chown=suci --from=models phi-4-mini-instruct-q4km /opt/suci/models/phi-4-mini-instruct-q4km
COPY --chown=suci --from=models runtime/llama-server-v1.2.0 /opt/suci/models/runtime/llama-server-v1.2.0
USER suci
WORKDIR /opt/suci
ENV SUCI_HOME=/opt/suci SUCI_LAKE_ROOT=/var/lib/suci/lake SUCI_KEYS_DIR=/var/lib/suci/keys SUCI_SETTINGS_FILES=""
EXPOSE 19490
# temporary files in the node's own folder (java.io.tmpdir is read once, at JVM start, so it is given here); ONNX Runtime's JNI without a warning
ENTRYPOINT ["sh", "-c", "t=${SUCI_TEMP_DIR:-${SUCI_HOME:-/opt/suci}/tmp}; mkdir -p \"$t\" && exec java --enable-native-access=ALL-UNNAMED $JAVA_OPTS -Djava.io.tmpdir=\"$t\" ${SUCI_SETTINGS_FILES:+-Dsuci.settings.file=$SUCI_SETTINGS_FILES} -jar /opt/suci/suci-app.jar \"$@\"", "suci-server"]
