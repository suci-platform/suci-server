# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# Sūci Server as a container: the jar the Maven build made (java/suci-app/target), nothing else. Build the jar first:
#   (cd java && ./mvnw -B install) && docker build -t suci-server .
# Settings come as in any install: SUCI_* variables, or settings files mounted and named in SUCI_SETTINGS_FILES (full paths).
FROM eclipse-temurin:25-jre
RUN useradd --system --uid 19490 --home-dir /opt/suci suci && mkdir -p /opt/suci /var/lib/suci/lake /var/lib/suci/keys && chown -R suci /opt/suci /var/lib/suci
COPY --chown=suci java/suci-app/target/suci-app-*.jar /opt/suci/suci-app.jar
USER suci
WORKDIR /opt/suci
ENV SUCI_HOME=/opt/suci SUCI_LAKE_ROOT=/var/lib/suci/lake SUCI_KEYS_DIR=/var/lib/suci/keys SUCI_SETTINGS_FILES=""
EXPOSE 19490
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS ${SUCI_SETTINGS_FILES:+-Dsuci.settings.file=$SUCI_SETTINGS_FILES} -jar /opt/suci/suci-app.jar \"$@\"", "suci-server"]
