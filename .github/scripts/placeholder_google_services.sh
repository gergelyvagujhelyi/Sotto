#!/bin/sh
# The real Firebase config is a secret that only release builds get. Tests, lint and the
# dependency report need nothing from it, just a well-formed file naming the app's package.
set -eu
cat > app/google-services.json <<'EOF'
{
  "project_info": {
    "project_number": "000000000000",
    "project_id": "ci-placeholder",
    "storage_bucket": "ci-placeholder.appspot.com"
  },
  "client": [
    {
      "client_info": {
        "mobilesdk_app_id": "1:000000000000:android:0000000000000000",
        "android_client_info": { "package_name": "com.vagujhelyigergely.sotto" }
      },
      "oauth_client": [],
      "api_key": [{ "current_key": "ci-placeholder" }],
      "services": { "appinvite_service": { "other_platform_oauth_client": [] } }
    }
  ],
  "configuration_version": "1"
}
EOF
