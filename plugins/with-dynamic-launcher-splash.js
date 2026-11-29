const fs = require('fs');
const path = require('path');
const {
  withAndroidManifest,
  withAndroidStyles,
  withDangerousMod,
  withMainActivity,
} = require('expo/config-plugins');

const variants = [
  {id: 'White', color: '#FFFFFFFF', enabled: true},
  {id: 'Tomato', color: '#FFFF6347', enabled: false},
  {id: 'Gray', color: '#FF9E9E9E', enabled: false},
  {id: 'Blue', color: '#FF2196F3', enabled: false},
  {id: 'Lavender', color: '#FFB2A4D4', enabled: false},
];

const setStyleItem = (style, name, value) => {
  style.item = Array.isArray(style.item) ? style.item : [];
  const existing = style.item.find(item => item?.$?.name === name);
  if (existing) {
    existing._ = value;
    return;
  }
  style.item.push({$: {name}, _: value});
};

const upsertStyle = (styles, name, parent, items = []) => {
  let style = styles.find(entry => entry?.$?.name === name);
  if (!style) {
    style = {$: {name}, item: []};
    styles.push(style);
  }
  if (parent) {
    style.$.parent = parent;
  }
  for (const [itemName, value] of items) {
    setStyleItem(style, itemName, value);
  }
};

const createLauncherAlias = (packageName, variant) => ({
  $: {
    'android:name': `.Launcher${variant.id}`,
    'android:enabled': String(variant.enabled),
    'android:exported': 'true',
    'android:icon': `@drawable/ic_launcher_${variant.id.toLowerCase()}`,
    'android:roundIcon': `@drawable/ic_launcher_${variant.id.toLowerCase()}`,
    'android:targetActivity': '.MainActivity',
    'android:theme': `@style/BootTheme.${variant.id}`,
  },
  'intent-filter': [
    {
      action: [{$: {'android:name': 'android.intent.action.MAIN'}}],
      category: [{$: {'android:name': 'android.intent.category.LAUNCHER'}}],
    },
  ],
});

const removeLauncherIntent = activity => {
  activity['intent-filter'] = (activity['intent-filter'] || []).filter(
    filter =>
      !filter.action?.some(
        action => action?.$?.['android:name'] === 'android.intent.action.MAIN',
      ),
  );
};

const withLauncherManifest = config =>
  withAndroidManifest(config, manifestConfig => {
    const application = manifestConfig.modResults.manifest.application?.[0];
    if (!application) {
      return manifestConfig;
    }
    const mainActivity = application.activity?.find(
      activity => activity?.$?.['android:name'] === '.MainActivity',
    );
    if (mainActivity) {
      removeLauncherIntent(mainActivity);
      mainActivity.$['android:theme'] = '@style/BootTheme';
    }
    application['activity-alias'] = variants.map(variant =>
      createLauncherAlias(manifestConfig.android?.package, variant),
    );
    return manifestConfig;
  });

const withLauncherStyles = config =>
  withAndroidStyles(config, stylesConfig => {
    const styles = stylesConfig.modResults.resources.style || [];
    stylesConfig.modResults.resources.style = styles;
    upsertStyle(styles, 'BootTheme', 'BootTheme.White');
    const bootTheme = styles.find(style => style?.$?.name === 'BootTheme');
    if (bootTheme) {
      bootTheme.item = [];
    }
    upsertStyle(styles, 'BootTheme.Base', 'Theme.BootSplash.EdgeToEdge', [
      ['postBootSplashTheme', '@style/AppTheme'],
      ['bootSplashBackground', '@color/bootsplash_background'],
    ]);
    for (const variant of variants) {
      upsertStyle(styles, `BootTheme.${variant.id}`, 'BootTheme.Base', [
        [
          'bootSplashLogo',
          `@drawable/bootsplash_logo_${variant.id.toLowerCase()}`,
        ],
      ]);
    }
    return stylesConfig;
  });

const bootSplashInitialization = `val bootTheme = LauncherIconModule.getBootTheme(this)
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
      splashScreen.setSplashScreenTheme(bootTheme)
    }
    RNBootSplash.init(this, bootTheme)`;

const withLauncherMainActivity = config =>
  withMainActivity(config, activityConfig => {
    let contents = activityConfig.modResults.contents;
    contents = contents.replace(
      /RNBootSplash\.init\(this,\s*(?:R\.style\.BootTheme|getBootTheme\(\)|LauncherIconModule\.getBootTheme\(this\))\)/,
      bootSplashInitialization,
    );
    activityConfig.modResults.contents = contents;
    return activityConfig;
  });

const writeLauncherResources = resRoot => {
  const drawable = path.join(resRoot, 'drawable');
  const drawableV26 = path.join(resRoot, 'drawable-v26');
  fs.mkdirSync(drawable, {recursive: true});
  fs.mkdirSync(drawableV26, {recursive: true});
  for (const variant of variants) {
    const id = variant.id.toLowerCase();
    fs.writeFileSync(
      path.join(drawable, `ic_launcher_foreground_${id}.xml`),
      `<bitmap xmlns:android="http://schemas.android.com/apk/res/android"
    android:gravity="center"
    android:src="@mipmap/ic_launcher_foreground"
    android:tint="${variant.color}"
    android:tintMode="src_in" />\n`,
    );
    fs.writeFileSync(
      path.join(drawableV26, `ic_launcher_${id}.xml`),
      `<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/iconBackground" />
    <foreground android:drawable="@drawable/ic_launcher_foreground_${id}" />
</adaptive-icon>\n`,
    );
  }
};

const copySplashResources = (projectRoot, resRoot) => {
  const sourceRoot = path.join(projectRoot, 'assets', 'bootsplash', 'android');
  for (const density of ['mdpi', 'hdpi', 'xhdpi', 'xxhdpi', 'xxxhdpi']) {
    const bucket = `drawable-${density}`;
    const sourceDir = path.join(sourceRoot, bucket);
    const targetDir = path.join(resRoot, bucket);
    fs.mkdirSync(targetDir, {recursive: true});
    for (const variant of variants) {
      const filename = `bootsplash_logo_${variant.id.toLowerCase()}.png`;
      fs.copyFileSync(
        path.join(sourceDir, filename),
        path.join(targetDir, filename),
      );
    }
  }
};

const patchGeneratedBootSplashFiles = (projectRoot, packageName) => {
  const mainActivityPath = path.join(
    projectRoot,
    'android',
    'app',
    'src',
    'main',
    'java',
    ...packageName.split('.'),
    'MainActivity.kt',
  );
  let mainActivity = fs.readFileSync(mainActivityPath, 'utf8');
  mainActivity = mainActivity.replace(
    /RNBootSplash\.init\(this,\s*(?:R\.style\.BootTheme|getBootTheme\(\)|LauncherIconModule\.getBootTheme\(this\))\)/,
    bootSplashInitialization,
  );
  fs.writeFileSync(mainActivityPath, mainActivity, 'utf8');
};

const withLauncherResources = config =>
  withDangerousMod(config, [
    'android',
    async modConfig => {
      const projectRoot = modConfig.modRequest.projectRoot;
      const resRoot = path.join(
        projectRoot,
        'android',
        'app',
        'src',
        'main',
        'res',
      );
      writeLauncherResources(resRoot);
      copySplashResources(projectRoot, resRoot);
      patchGeneratedBootSplashFiles(
        projectRoot,
        modConfig.android?.package || 'com.vegatv.ib',
      );
      return modConfig;
    },
  ]);

module.exports = function withDynamicLauncherSplash(config) {
  config = withLauncherManifest(config);
  config = withLauncherStyles(config);
  config = withLauncherMainActivity(config);
  return withLauncherResources(config);
};
