---
name: mytvb-m3e
sources:
  - myblbl-ui-redesign.html
---

# mytvb-m3e

Design-system file for the design skill. `design-lint.mjs` reads the four token tables; keep their layout. Edit values and the usage notes freely.

## Colors

| Token | Value | Use |
| --- | --- | --- |
| `--surface` | `#111113` | #mytvb-design |
| `--sc-low` | `#1b1b1f` | #mytvb-design |
| `--sc` | `#202024` | #mytvb-design |
| `--sc-high` | `#2a2a2f` | #mytvb-design |
| `--sc-highest` | `#333338` | #mytvb-design |
| `--on-surface` | `#e6e3ea` | #mytvb-design |
| `--on-surface-var` | `#c6c3cf` | #mytvb-design |
| `--outline` | `#48454f` | #mytvb-design |
| `--outline-var` | `#5a5764` | #mytvb-design |
| `--primary` | `#bb86fc` | #mytvb-design |
| `--on-primary` | `#21005d` | #mytvb-design |
| `--primary-c` | `#4a248f` | #mytvb-design |
| `--on-primary-c` | `#eadcff` | #mytvb-design |
| `--secondary` | `#cbc2db` | #mytvb-design |
| `--secondary-c` | `#464058` | #mytvb-design |
| `--on-secondary-c` | `#e8def8` | #mytvb-design |
| `--scrim` | `rgba(0,0,0,.6)` | #mytvb-design |
| `--toolbar` | `rgba(42,42,47,.94)` | #mytvb-design |
| `--clock-bg` | `rgba(255,255,255,.14)` | #mytvb-design |
| `--clock-border` | `rgba(255,255,255,.26)` | #mytvb-design |
| `--glow` | `rgba(187,134,252,.30)` | #mytvb-design |
| `--surface (#mytvb-design.light)` | `#fdf8fb` | #mytvb-design.light |
| `--sc-low (#mytvb-design.light)` | `#f5eef3` | #mytvb-design.light |
| `--sc (#mytvb-design.light)` | `#efe7ee` | #mytvb-design.light |
| `--sc-high (#mytvb-design.light)` | `#e9dfe8` | #mytvb-design.light |
| `--sc-highest (#mytvb-design.light)` | `#e3d8e2` | #mytvb-design.light |
| `--on-surface (#mytvb-design.light)` | `#1c1a1f` | #mytvb-design.light |
| `--on-surface-var (#mytvb-design.light)` | `#4a4550` | #mytvb-design.light |
| `--outline (#mytvb-design.light)` | `#cdc5cd` | #mytvb-design.light |
| `--outline-var (#mytvb-design.light)` | `#d9d0d9` | #mytvb-design.light |
| `--primary (#mytvb-design.light)` | `#c31756` | #mytvb-design.light |
| `--on-primary (#mytvb-design.light)` | `#ffffff` | #mytvb-design.light |
| `--primary-c (#mytvb-design.light)` | `#ffd9e6` | #mytvb-design.light |
| `--on-primary-c (#mytvb-design.light)` | `#3e0020` | #mytvb-design.light |
| `--secondary (#mytvb-design.light)` | `#745863` | #mytvb-design.light |
| `--secondary-c (#mytvb-design.light)` | `#f3dde6` | #mytvb-design.light |
| `--on-secondary-c (#mytvb-design.light)` | `#4a2136` | #mytvb-design.light |
| `--scrim (#mytvb-design.light)` | `rgba(0,0,0,.45)` | #mytvb-design.light |
| `--toolbar (#mytvb-design.light)` | `rgba(238,231,240,.96)` | #mytvb-design.light |
| `--clock-bg (#mytvb-design.light)` | `rgba(0,0,0,.07)` | #mytvb-design.light |
| `--clock-border (#mytvb-design.light)` | `rgba(0,0,0,.16)` | #mytvb-design.light |
| `--glow (#mytvb-design.light)` | `rgba(195,23,86,.28)` | #mytvb-design.light |

## Fonts

None found in the sources. Add tokens here if the design should be bound to them.

## Spacing

| Token | Value | Use |
| --- | --- | --- |
| `literal-space-2` | `2px` | literal, used 5x |
| `literal-space-4` | `4px` | literal, used 6x |
| `literal-space-6` | `6px` | literal, used 5x |
| `literal-space-8` | `8px` | literal, used 8x |
| `literal-space-10` | `10px` | literal, used 9x |
| `literal-space-12` | `12px` | literal, used 8x |
| `literal-space-14` | `14px` | literal, used 8x |
| `literal-space-16` | `16px` | literal, used 5x |
| `literal-space-18` | `18px` | literal, used 4x |
| `literal-space-20` | `20px` | literal, used 3x |
| `literal-space-22` | `22px` | literal, used 6x |
| `literal-space-24` | `24px` | literal, used 4x |
| `literal-space-26` | `26px` | 大档：chip 行内距、组间距（4 的倍数递增） |
| `literal-space-28` | `28px` | 大档：行右内距、面板内距 |
| `literal-space-30` | `30px` | 大档：tonal 按钮内距 |
| `literal-space-32` | `32px` | 大档：页签内距、卡片内距 |
| `literal-space-34` | `34px` | 大档：内容区顶部留白 |
| `literal-space-36` | `36px` | 大档：按钮内距 |
| `literal-space-40` | `40px` | 大档：内容区底部留白 |
| `literal-space-44` | `44px` | 大档：设置页顶部留白 |
| `literal-space-48` | `48px` | 大档：区块间距 |
| `literal-space-54` | `54px` | 大档：TV 安全区（1080p 四边 5%） |

## Radii

| Token | Value | Use |
| --- | --- | --- |
| `radius-sm` | `8px` | 封面/小图 |
| `radius-md` | `16px` | 卡片、列表块、焦点框 |
| `radius-lg` | `28px` | 面板、弹窗 |
| `radius-full` | `999px` | 按钮、chip、胶囊 |

## Usage

Imported by import-design-system.mjs from 1 file(s); review the roles before relying on it.
- Use these tokens only. Where a token is a CSS custom property, define it in `:root` and reference it as `var(--name)`.
- `--primary` 是唯一强调色：黑主题 `#bb86fc`（紫），浅色主题 `#c31756`（粉）。选中态、播放中、收藏、焦点描边一律用它，不再引入第二强调色。
- 字体栈 `"PingFang SC","Microsoft YaHei",system-ui,sans-serif`：显示（大标题）与正文共用一套，仅以字号/字重区分档位。
- 间距以 4 的倍数为主，遵循既有档位（2/4/6/8/10/12/14/16/18/20/22/24），更大间距按 4 的倍数递增（如 26/28/30/34/44/54）。
- 圆角阶同屏 ≤3 阶：8（封面/小图）、16（卡片、列表块、焦点框）、28（面板、弹窗）、999（按钮、chip、胶囊）。
- 已删除 4 个 literal 颜色（`#31323e`/`#1a1b22`/`#cdd3e2`/`#eceff5`）：它们是基准稿视频封面的临时渐变底色，不构成系统色档，新稿一律不用裸 hex。
