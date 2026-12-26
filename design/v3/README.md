# MyTVB 设计稿 v3

**一句话**:风格 = 方案 B「BiliCO 皮肤 × 我方骨架」;HTML 设计稿,纯静态、无构建;横屏 1920×1080(TV,方向键焦点)+ 竖屏 1080×2400(手机,触摸);黑 / 白双主题,强调色可切。

## 怎么看

- 浏览器直接打开各 html;每页顶部工具条可切 page / state / 横竖屏 / 主题 / 强调色 / 动效速度。
- 首页(01)另有 分辨率 / 界面缩放 / 文字 / 卡片 四组切换。
- 地址栏 hash 可直达,如 `01-home-content-landscape-dark-violet`、`00-states-states-demo-content-portrait-dark-violet`(page id 含连字符时整段写入)。

## 文件索引

| 文件 | 内容 | 备注 |
| --- | --- | --- |
| `base.css` + `base.js` | 公共层 | 所有页面共用;图标为线性一套,勿混入填充型 |
| `00-states.html` | 状态规范 | 状态组件 / 骨架 / 列表尾部的规范与示例 |
| `01-home.html` | 首页全状态 | 内容 / 加载中 / 加载失败 / 加载更多 / 没有更多 / 未登录 / 无内容 / 无网络,已声明自适应 |
| `02-motion-focus.html` | 横屏动效与焦点规范 | 动效速查表在本页 |
| `03-motion-portrait.html` | 竖屏动效规范 | 触摸 / 按压 / 页面切换 |
| `04-adaptive.html` | 尺寸适配规范 | 「落码对照」在本页 |
| `../style-explore/` | 风格探索三方案 | `b-bilico-skin.html` 为选中的风格基线;`index.html` 为对比索引 |
| `../Screenshot/` | 官方 TV 客户端截图 | 首页形态的权威参考 |
| `../design-system/mytvb-m3e.md` | 旧版设计系统说明 | 历史稿,与 v3 冲突处以 v3 为准 |

## 公共层约定

- 画板:`.board[data-page][data-orient]` = 外壳 + 多个 `.state-view[data-state]`,切状态只换内容区。
- 注册:`ZUI.init({title,note,pages,states,adaptive})`;`pages[i].states` 可每页独立。
- hash:`#<page>-<state>-<orientation>-<theme>-<accent>`;accent 只认 `violet/pink/blue`;page id 可含连字符(整段写入),**state id 不能含连字符,用驼峰**;`~` 追加段 `~r=1280x720~u=125~t=115~c=1`(分辨率 / 界面缩放 / 文字 / 卡片偏移)、`~embed=1` 嵌入模式。
- 焦点:`.f` 三件套;含焦点的 overflow 容器必须 `padding: var(--f-pad)` + 负 margin 抵消。
- 尺寸:写 `calc(N * var(--u-px))`,字号再乘 `var(--ts)`;封面角标文字与图标不乘 `--ts`;随字号联动的尺寸用 `em`。
- 自适应:声明 `adaptive:true` 的页面才有四组切换;外壳按弹性布局(主区 `flex:1; min-width:0`,滚动区 `flex:1; min-height:0` + `--f-pad` 内衬,含文字容器用 `min-height`,列数不写死随 `--cols`)。
- 常用动效 API:`ZUI.tabs / navInd / swap / stagger / flip / pagePush / pagePop / burst / demo / onAdapt`,速查表见 02 页。

## 已定案的设计决策

1. **风格**:中性灰底(深 `#303030` / 浅 `#F0F1F2`)、Squircle 近似圆角、悬浮玻璃导航栏与控制条、封面即卡片(无容器底)、页签胶囊选中、直线进度条;强调色单变量 `--accent`,深色主题紫 `#bb86fc`,可切粉 / 蓝。
2. **视频卡片**:封面 16:9 圆角,左下播放 / 弹幕、右下时长;标题固定两行高;标题下一行 = 点赞橙标或 UP 头像 + UP 名 + 日期;横屏默认标准档 4 列。
3. **横屏左侧导航**:搜索固定最上 → 入口区纵向可滚(露出半个 + 上下渐隐)→ 分隔线 → 齿轮「设置」+ 头像;入口顺序 = 首页、分区、动态、直播、电视直播、影视、广播、红果短剧、我的;图标全套线性(不要与 `icons.json` 的填充型混排);入口名按 App `strings.xml`;选中项有竖向滑动指示条。
4. **竖屏**:顶部描边胶囊搜索框(不放头像、不放搜索钮);页签;内容;悬浮胶囊底栏(高 120、距底 32、左右 24,横向滚动,第 7 个入口露半 + 右端渐隐);竖屏不落焦点圈。
5. **焦点(横屏)**:`.f` = 3px 强调色描边 + 弱发光 + 放大 1.05 + 10% 状态层;聚焦 110ms / 失焦 80ms / 按下 scale .97 130ms;上下移焦须与当前元素有水平投影重叠;向左进导航优先落选中项;向上进页签行优先落选中项;带入滚动 200ms、余量 16px;选中 ≠ 聚焦(选中指示器与焦点描边分层)。
6. **间距**:页签到首行卡片间距 40 × `--u`。
7. **状态组件**:`.st`(`--empty` / `--guest` / `--offline` / `--noresult` / `--error` / `--loading`)、骨架 `.sk`、列表尾部 `.ft`、播放器状态 `.pl-state`、二维码 `.qr`;状态文案沿用 App `strings.xml`。
8. **动效**:时长 / 曲线 / 弹簧 token 取自开源项目 Costben/BiliCO 源码(速查表在 02 页):页面滑入 320ms + 下层视差 25%;卡片展开成详情页 420ms、返回回弹弹簧;页签指示器挤压拉伸;骨架→内容溶解 260ms;弹层进 250ms / 出 150ms;播放器控制条 200 / 150ms。
9. **尺寸适配**:四维 = 分辨率(横屏 720p~4K、超宽、4:3;竖屏 720×1280~1440×3200)/ 界面缩放 6 档(80~150%)/ 文字 5 档(90~150%)/ 卡片 4 档(紧凑 +1 列、标准、大 −1、特大 −2);密度与列数公式与 App 现有实现一致(`UiScale.designScale`、`WideScreenGrid.adaptiveSpanCount`);文字档只放大字、容器跟随撑高;详见 04 页。

## 待办

- 按页面模板族铺开其余页面:网格列表页、详情页、播放器、搜索页、设置页、登录、各类弹层、竖屏全屏流——页面范围按 App 侧栏入口与设置 / 登录 / 播放器定。
- 每页所有状态 × 横竖屏;页面稿声明 `adaptive:true` 并沿用公共层。
- 出 v3 总览页 `design/v3/index.html`。
- 落码时的对照与待改点见 04 页「落码对照」。

## 注意

- 改稿前先重读文件,勿凭记忆改。
- 可用 headless Edge 截图与 CDP 做自检。
- 验收要覆盖「运行期点工具条切换」路径,不只看默认 hash。
- 参考开源项目 Costben/BiliCO 与 Starfallan/PiliNara 的只是观感与动效参数;TV 端交互以本稿焦点规则为准。
