// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * The connection off the host (S15 §5): {@link com.ash.suci.hosted.HostedSettings} (one endpoint's launch settings, none by default) and
 * {@link com.ash.suci.hosted.HostedHttp}, the only class in the server that opens a connection to a hosted model. Kept apart so that one place is
 * reviewed and tested for TLS, redirects, proxies, the API key and providers' error bodies.
 */
package com.ash.suci.hosted;
