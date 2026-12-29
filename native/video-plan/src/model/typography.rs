use super::{default_true, AspectRatio, EditRequest, OverlayItem, OverlayKind};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum LayoutPreset {
    Portrait,
    Split,
    Landscape,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum FontStyle {
    Regular,
    Bold,
    Italic,
    BoldItalic,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TextPlacement {
    pub x: f32,
    pub y: f32,
    pub size: f32,
    pub style: FontStyle,
}

impl TextPlacement {
    fn clamped(self) -> Self {
        Self {
            x: self.x.clamp(0.1, 0.9),
            y: self.y.clamp(0.05, 0.95),
            size: self.size.clamp(24., 96.),
            ..self
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CaptionLayout {
    pub preset: LayoutPreset,
    pub caption: TextPlacement,
    pub title: TextPlacement,
    pub show_title: bool,
    pub locked: bool,
}

impl CaptionLayout {
    pub fn initial(preset: LayoutPreset) -> Self {
        let y = match preset {
            LayoutPreset::Portrait => 0.5 + 575. / 1920.,
            LayoutPreset::Split => 0.5,
            LayoutPreset::Landscape => 0.94,
        };
        Self {
            preset,
            locked: false,
            show_title: true,
            caption: TextPlacement {
                x: 0.5,
                y,
                size: 56.,
                style: FontStyle::Bold,
            },
            title: TextPlacement {
                x: 0.5,
                y: 0.17,
                size: 68.,
                style: FontStyle::Bold,
            },
        }
    }

    pub fn aspect(self) -> AspectRatio {
        if self.preset == LayoutPreset::Landscape {
            AspectRatio::Landscape16x9
        } else {
            AspectRatio::Portrait9x16
        }
    }

    pub fn position_titles(self, overlays: &mut Vec<OverlayItem>) {
        overlays.retain(|item| self.show_title || item.kind != OverlayKind::Title);
        for title in overlays
            .iter_mut()
            .filter(|item| item.kind == OverlayKind::Title)
        {
            title.x = Some(self.title.x);
            title.y = Some(self.title.y);
            title.scale = 1.;
            title.rotation_degrees = 0.;
            title.opacity = 1.;
            title.entrance_anim = Default::default();
            title.keyframes.clear();
            title.style_preset = "minimal".into();
        }
    }

    fn clamped(self) -> Self {
        Self {
            caption: self.caption.clamped(),
            title: self.title.clamped(),
            ..self
        }
    }

    pub fn line_units(self) -> usize {
        let wide = self.preset == LayoutPreset::Landscape;
        let width = if wide { 1920.0 } else { 1080.0 };
        let usable =
            (2.0 * self.caption.x.min(1.0 - self.caption.x)).min(if wide { 0.7 } else { 0.8 });
        (width * usable / self.caption.size - 1.).floor().max(1.) as usize
    }
}

impl EditRequest {
    /// Preserve the user's typography even when a short-form preset changes several fields together.
    pub fn preserve_locked_layout(&mut self, previous: &Self) {
        if previous
            .caption_style
            .as_ref()
            .and_then(|s| s.layout)
            .is_some_and(|l| l.locked)
        {
            self.aspect_ratio = previous.aspect_ratio;
            self.caption_preset = previous.caption_preset;
            self.caption_font_id.clone_from(&previous.caption_font_id);
            self.apply_font_to_titles = previous.apply_font_to_titles;
            self.caption_style.clone_from(&previous.caption_style);
            self.override_max_caption_chars = previous.override_max_caption_chars;
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum CaptionBackgroundStyle {
    #[default]
    None,
    GradientFade,
    PerLine,
    Block,
}

fn default_bg_color() -> String {
    "#000000".to_owned()
}

fn default_bg_alpha() -> f32 {
    0.72
}

fn default_bg_round_radius() -> f32 {
    0.25
}

fn default_bg_padding() -> f32 {
    0.35
}

/// Optional backdrop strip behind subtitle lines (feathered gradient fade, per-line strip, or block).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CaptionBackground {
    #[serde(default)]
    pub style: CaptionBackgroundStyle,
    #[serde(default = "default_bg_color")]
    pub color: String,
    #[serde(default = "default_bg_alpha")]
    pub alpha: f32,
    #[serde(default = "default_bg_round_radius")]
    pub round_radius: f32,
    #[serde(default = "default_bg_padding")]
    pub padding: f32,
}

impl Default for CaptionBackground {
    fn default() -> Self {
        Self {
            style: CaptionBackgroundStyle::None,
            color: default_bg_color(),
            alpha: default_bg_alpha(),
            round_radius: default_bg_round_radius(),
            padding: default_bg_padding(),
        }
    }
}

impl CaptionBackground {
    pub fn clamped(self) -> Self {
        Self {
            style: self.style,
            color: sanitize_hex_color(self.color, default_bg_color),
            alpha: self.alpha.clamp(0.0, 1.0),
            round_radius: self.round_radius.clamp(0.0, 1.0),
            padding: self.padding.clamp(0.0, 1.0),
        }
    }
}

fn default_text_color() -> String {
    "#FFFFFF".to_owned()
}

fn default_outline_color() -> String {
    "#0C0C0E".to_owned()
}

fn default_outline_width() -> f32 {
    0.35
}

fn default_soft_fade_ms() -> u32 {
    120
}

fn sanitize_hex_color(raw: String, fallback: fn() -> String) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with('#')
        && (trimmed.len() == 7 || trimmed.len() == 9)
        && trimmed[1..].bytes().all(|b| b.is_ascii_hexdigit())
    {
        trimmed.to_owned()
    } else {
        fallback()
    }
}

/// Fine-grained restrained subtitle styling (stroke color/width, soft fade-in/out, and optional backdrop strip).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CaptionStyleConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub layout: Option<CaptionLayout>,
    #[serde(default = "default_text_color")]
    pub text_color: String,
    #[serde(default = "default_true")]
    pub outline: bool,
    #[serde(default = "default_outline_color")]
    pub outline_color: String,
    #[serde(default = "default_outline_width")]
    pub outline_width: f32,
    #[serde(default = "default_soft_fade_ms")]
    pub soft_fade_ms: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub background: Option<CaptionBackground>,
    #[serde(default)]
    pub word_highlight: bool,
    #[serde(default = "default_highlight_color")]
    pub highlight_color: String,
    #[serde(default)]
    pub word_pop: bool,
}

fn default_highlight_color() -> String {
    "#FFD166".to_owned()
}

impl Default for CaptionStyleConfig {
    fn default() -> Self {
        Self {
            layout: None,
            text_color: default_text_color(),
            outline: true,
            outline_color: default_outline_color(),
            outline_width: default_outline_width(),
            soft_fade_ms: default_soft_fade_ms(),
            background: None,
            word_highlight: false,
            highlight_color: default_highlight_color(),
            word_pop: false,
        }
    }
}

impl CaptionStyleConfig {
    pub fn clamped(self) -> Self {
        let text_color = sanitize_hex_color(self.text_color, default_text_color);
        let outline_color = sanitize_hex_color(self.outline_color, default_outline_color);
        let highlight_color = sanitize_hex_color(self.highlight_color, default_highlight_color);
        Self {
            layout: self.layout.map(CaptionLayout::clamped),
            text_color,
            outline: self.outline,
            outline_color,
            outline_width: self.outline_width.clamp(0.0, 1.0),
            soft_fade_ms: self.soft_fade_ms.min(600),
            background: self.background.map(CaptionBackground::clamped),
            word_highlight: self.word_highlight,
            highlight_color,
            word_pop: self.word_pop,
        }
    }
}
