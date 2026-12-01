const fs = require('fs');
const path = require('path');
const { withDangerousMod } = require('expo/config-plugins');

const RULES = `
# Add any project specific keep options here:

# libtorrent4j (Required for JNI to find the classes and methods)
-keep class org.libtorrent4j.** { *; }
-keep interface org.libtorrent4j.** { *; }
-keep enum org.libtorrent4j.** { *; }

# Keep custom native modules (both com.vega and dynamic package)
-keep class com.vega.** { *; }
`;

const WEBVIEW_BRIDGE_RULES = `
# Preserve WebView @JavascriptInterface methods and annotations in release builds
-keepattributes JavascriptInterface
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.vega.** { *; }
`;

module.exports = function withProguardRules(config) {
  return withDangerousMod(config, [
    'android',
    async (cfg) => {
      const proguardRulesFile = path.join(
        cfg.modRequest.projectRoot,
        'android',
        'app',
        'proguard-rules.pro'
      );
      
      const packageName = cfg.android?.package || 'com.vegatv.ib';

      if (fs.existsSync(proguardRulesFile)) {
        let content = fs.readFileSync(proguardRulesFile, 'utf8');
        let updated = false;
        if (!content.includes('org.libtorrent4j')) {
          content += RULES;
          // Add the current package name to proguard rules
          if (packageName !== 'com.vega') {
            content += `-keep class ${packageName}.** { *; }\n`;
          }
          updated = true;
        }
        if (!content.includes('@android.webkit.JavascriptInterface')) {
          content += WEBVIEW_BRIDGE_RULES;
          updated = true;
        }
        if (updated) {
          fs.writeFileSync(proguardRulesFile, content, 'utf8');
        }
      }
      return cfg;
    },
  ]);
};
