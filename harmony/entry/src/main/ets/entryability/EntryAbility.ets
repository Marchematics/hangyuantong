import { AbilityConstant, Configuration, ConfigurationConstant, UIAbility, Want } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { setThemeApplier } from '../bridge/ReqBridge';

const TAG: string = 'HYT';

/** 网页的地面色（和 `web/app.css` 里 `--bg` 同一组值，改一处必须改另一处）。
 *
 *  🔴 为什么原生要知道网页的颜色：状态栏和底部手势条现在是**透明**的，
 *     透出来的就是窗口底色。窗口底色和网页不一样，顶上就是一条明显不同的
 *     色带 —— 这正是「沉浸」没做到的样子。 */
const BG_LIGHT: string = '#edf6ff';
const BG_DARK: string = '#0b1322';

/**
 * 鸿蒙入口。
 *
 * 🔴 这里**不写业务**。整个 App 的界面和数据层都在 `rawfile/web/` 里那份
 *    index.html 中（和 Android 版同一份代码），原生这侧只做三件事：
 *    起一个全屏 Web 容器、把 `Android.req` 那颗桥接上、把系统栏调成沉浸。
 *    另写一套 ArkTS 界面 = 两套真相源，改一处永远忘另一处 —— Android 版
 *    吃过这个亏（`native.js` 和 `bridge.py` 各抄一遍，口径慢慢就岔了）。
 */
export default class EntryAbility extends UIAbility {
  /** 主窗口。系统栏的属性和底色都挂在它上面，只拿得到这一次。 */
  private win: window.Window | null = null;

  /** 用户选的外观档位（'auto' / 'dark' / 'light'），由网页通过 `barsTheme` 报上来。
   *  'auto' 才问系统；另外两档是用户明确指定，系统换色时也不许被覆盖。 */
  private themePref: string = 'auto';

  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(0x0000, TAG, 'EntryAbility onCreate');
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index', (err) => {
      if (err.code) {
        hilog.error(0x0000, TAG, 'loadContent 失败 %{public}s', JSON.stringify(err));
      }
    });
    try {
      this.win = windowStage.getMainWindowSync();
      // 窗口拿到之后再接网页那边报上来的档位 —— 桥可能比窗口早，
      // 所以 setThemeApplier 自己会立刻按当前档位涂一遍（不用等第一次切换）。
      setThemeApplier((p: string) => {
        this.themePref = p;
        this.applyTheme();
      });
      this.applyTheme();
    } catch (e) {
      // 拿不到窗口不该让 App 起不来：那样用户看到的是白屏，比一条灰带糟得多。
      hilog.error(0x0000, TAG, '主窗口拿不到，系统栏保持默认');
    }
  }

  /**
   * 系统切了深色/浅色。
   *
   * 🔴 不接这一条，用户在系统里切成深色之后，状态栏图标还是黑的 ——
   *    压在深色网页上等于看不见（时间、电量、信号全消失）。这种「不是崩、
   *    但就是不对」的问题最容易被当成偶发，因为重开一次又是好的。
   */
  onConfigurationUpdate(newConfig: Configuration): void {
    super.onConfigurationUpdate(newConfig);
    // 🔴 走 applyTheme 而不是直接按系统色涂：用户如果选了「始终深色」，
    //    系统切成浅色时也不该把状态栏跟着变浅 —— 那一下会压在深色网页上。
    this.applyTheme();
  }

  private isDark(): boolean {
    return this.context.config.colorMode ===
      ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
  }

  /** 按「用户档位」算出这一刻该用深色还是浅色，然后涂系统栏。 */
  private applyTheme(): void {
    let dark: boolean = this.isDark();
    if (this.themePref === 'dark') {
      dark = true;
    } else if (this.themePref === 'light') {
      dark = false;
    }
    this.paintSystemBars(dark);
  }

  /**
   * 系统栏调成「沉浸」：两条都透明，透出和网页一样的底色，图标跟随明暗。
   *
   * ## 为什么不做成「网页内容顶到状态栏底下」
   *
   * `setWindowLayoutFullScreen(true)` 能让网页盖到状态栏下面，看起来更彻底，
   * 但网页那边所有的顶部留白都是按「WebView 从状态栏下面开始」写的 ——
   * 一改，课表页那张卡的标题会直接压在时钟上，而且是**每一页**都要重排。
   * 而 ArkWeb 里 `env(safe-area-inset-top)` 拿不拿得到，各版本不一致。
   *
   * 现在这条路径的观感和「内容顶上去」几乎一样（底色同色、没有分界线），
   * 代价却是零：网页一像素都不用动。真要做到无缝，得先在网页侧补一套
   * 安全区内边距，那是另一件事。
   */
  private paintSystemBars(dark: boolean): void {
    const w = this.win;
    if (w === null) {
      return;
    }
    try {
      w.setWindowBackgroundColor(dark ? BG_DARK : BG_LIGHT);
      w.setWindowSystemBarProperties({
        statusBarColor: '#00000000',
        navigationBarColor: '#00000000',
        // 「光感」：图标颜色跟着底色走。深色底上黑图标等于消失。
        statusBarContentColor: dark ? '#FFFFFF' : '#1A1A1A',
        navigationBarContentColor: dark ? '#FFFFFF' : '#1A1A1A',
      });
    } catch (e) {
      hilog.warn(0x0000, TAG, '系统栏没调成（保持默认）');
    }
  }

  onDestroy(): void {
    hilog.info(0x0000, TAG, 'EntryAbility onDestroy');
  }
}
