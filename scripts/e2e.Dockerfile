# Gradle + JDK 25 plus Playwright's Chromium, Firefox and WebKit with their OS packages, for scripts/e2e.sh.
# Browsers live in /ms-playwright so any uid can use them.
FROM gradle:jdk25@sha256:252142bf1c383d09281569bafad41e4cd4e5bb1e08f275fe3e735adb761e20e4
ARG PLAYWRIGHT_VERSION
# Of the two jars below, from gradle/verification-metadata.xml: scripts/e2e.sh hands them over.
ARG DRIVER_SHA256
ARG DRIVER_BUNDLE_SHA256
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
# The node that Playwright bundles needs libatomic1, which gradle:jdk25 (Ubuntu 26.04) lacks. Playwright's
# install --with-deps then runs apt-get update and apt-get install for the browsers itself; the RUN removes the lists.
RUN set -eux; \
    test -n "$PLAYWRIGHT_VERSION"; \
    case "$(dpkg --print-architecture)" in \
      amd64) node_dir=linux ;; \
      arm64) node_dir=linux-arm64 ;; \
      *) echo "unsupported architecture" >&2; exit 1 ;; \
    esac; \
    repo=https://repo1.maven.org/maven2/com/microsoft/playwright; \
    work=$(mktemp -d); cd "$work"; \
    fetch() { local file="$1" url="$2"; curl --proto =https --proto-redir =https -fsSLo "$file" "$url"; }; \
    fetch driver.jar "$repo/driver/$PLAYWRIGHT_VERSION/driver-$PLAYWRIGHT_VERSION.jar"; \
    fetch bundle.jar "$repo/driver-bundle/$PLAYWRIGHT_VERSION/driver-bundle-$PLAYWRIGHT_VERSION.jar"; \
    printf '%s\n' "$DRIVER_SHA256  driver.jar" "$DRIVER_BUNDLE_SHA256  bundle.jar" | sha256sum -c -; \
    unzip -q driver.jar 'driver/package/*'; \
    unzip -q bundle.jar "driver/$node_dir/node"; \
    chmod +x "driver/$node_dir/node"; \
    apt-get update; \
    apt-get install -y --no-install-recommends libatomic1; \
    (cd driver/package && "../$node_dir/node" cli.js install --with-deps chromium firefox webkit); \
    chmod -R a+rX /ms-playwright; \
    cd /; rm -rf "$work" /var/lib/apt/lists/*

# Installing OS packages needs root; running the browsers and tests does not.
USER gradle
