//! 全局主题、字体与自绘控件。
//!
//! egui 的默认观感比较朴素，这里统一收口配色、圆角、字体和若干
//! 自绘控件（导航项、图标按钮、进度条、分段选择器等），让界面更接近
//! 现代音乐客户端。

use std::sync::Arc;

use eframe::egui::{
    self, pos2, vec2, Align2, Color32, CornerRadius, FontData, FontDefinitions, FontFamily, FontId,
    Frame, Margin, Rect, Response, RichText, Sense, Shadow, Shape, Stroke, StrokeKind, Ui, Vec2,
};

pub const ACCENT: Color32 = Color32::from_rgb(0, 113, 227);
const ACCENT_HOVER: Color32 = Color32::from_rgb(0, 119, 237);
const SYSTEM_RED: Color32 = Color32::from_rgb(255, 59, 48);

// ------------------------------------------------------------------ 配色

#[derive(Clone, Copy)]
pub struct Palette {
    pub dark: bool,
    pub bg: Color32,
    pub panel: Color32,
    pub card: Color32,
    pub card_hover: Color32,
    pub button: Color32,
    pub stroke: Color32,
    pub stroke_strong: Color32,
    pub text: Color32,
    pub weak: Color32,
    pub accent: Color32,
    pub accent_hover: Color32,
    pub accent_soft: Color32,
    pub input: Color32,
}

impl Palette {
    pub fn of(light: bool) -> Self {
        if light {
            Self {
                dark: false,
                bg: Color32::from_rgb(245, 245, 247),
                panel: Color32::from_rgb(245, 245, 247),
                card: Color32::from_rgb(255, 255, 255),
                card_hover: Color32::from_rgb(239, 239, 244),
                button: Color32::from_rgb(232, 232, 237),
                stroke: Color32::from_rgb(229, 229, 234),
                stroke_strong: Color32::from_rgb(209, 209, 214),
                text: Color32::from_rgb(29, 29, 31),
                weak: Color32::from_rgb(110, 110, 115),
                accent: ACCENT,
                accent_hover: ACCENT_HOVER,
                accent_soft: Color32::from_rgba_unmultiplied(0, 113, 227, 26),
                input: Color32::from_rgb(245, 245, 247),
            }
        } else {
            Self {
                dark: true,
                bg: Color32::from_rgb(9, 10, 13),
                panel: Color32::from_rgb(9, 10, 13),
                card: Color32::from_rgb(28, 28, 30),
                card_hover: Color32::from_rgb(44, 44, 46),
                button: Color32::from_rgb(44, 44, 46),
                stroke: Color32::from_rgb(56, 56, 58),
                stroke_strong: Color32::from_rgb(72, 72, 74),
                text: Color32::from_rgb(245, 245, 247),
                weak: Color32::from_rgb(161, 161, 166),
                accent: ACCENT,
                accent_hover: ACCENT_HOVER,
                accent_soft: Color32::from_rgba_unmultiplied(10, 132, 255, 38),
                input: Color32::from_rgb(28, 28, 30),
            }
        }
    }

    pub fn for_ui(ui: &Ui) -> Self {
        Self::of(!ui.visuals().dark_mode)
    }

    pub fn from_ctx(ctx: &egui::Context) -> Self {
        Self::of(!ctx.style().visuals.dark_mode)
    }

    /// 轻量的悬停底色。
    pub fn hover(&self) -> Color32 {
        if self.dark {
            Color32::from_white_alpha(12)
        } else {
            Color32::from_black_alpha(9)
        }
    }

    pub fn accent_alpha(&self, alpha: u8) -> Color32 {
        Color32::from_rgba_unmultiplied(self.accent.r(), self.accent.g(), self.accent.b(), alpha)
    }
}

// ------------------------------------------------------------------ 字体

pub fn setup_fonts(ctx: &egui::Context) {
    let mut fonts = FontDefinitions::default();

    let latin = load_font(&mut fonts, "latin", "C:\\Windows\\Fonts\\SegUIVar.ttf", 0)
        || load_font(&mut fonts, "latin", "C:\\Windows\\Fonts\\segoeui.ttf", 0);
    let cjk = load_font(&mut fonts, "cjk", "C:\\Windows\\Fonts\\msyh.ttc", 0)
        || load_font(&mut fonts, "cjk", "C:\\Windows\\Fonts\\simhei.ttf", 0);
    let bold = load_font(&mut fonts, "bold", "C:\\Windows\\Fonts\\msyhbd.ttc", 0);

    if let Some(family) = fonts.families.get_mut(&FontFamily::Proportional) {
        if latin {
            family.insert(0, "latin".to_string());
        }
        if cjk {
            family.push("cjk".to_string());
        }
    }
    if cjk {
        if let Some(family) = fonts.families.get_mut(&FontFamily::Monospace) {
            family.push("cjk".to_string());
        }
    }

    // 标题使用更粗的字体族群，缺字时回退到常规拉丁/中文字体。
    let mut display = Vec::new();
    if bold {
        display.push("bold".to_string());
    }
    if latin {
        display.push("latin".to_string());
    }
    if cjk {
        display.push("cjk".to_string());
    }
    if display.is_empty() {
        display = fonts
            .families
            .get(&FontFamily::Proportional)
            .cloned()
            .unwrap_or_default();
    }
    fonts
        .families
        .insert(FontFamily::Name("display".into()), display);

    ctx.set_fonts(fonts);
}

fn load_font(fonts: &mut FontDefinitions, name: &str, path: &str, index: u32) -> bool {
    let Ok(bytes) = std::fs::read(path) else {
        return false;
    };
    let mut data = FontData::from_owned(bytes);
    data.index = index;
    fonts.font_data.insert(name.to_string(), Arc::new(data));
    true
}

pub fn display(size: f32) -> FontId {
    FontId::new(size, FontFamily::Name("display".into()))
}

// ------------------------------------------------------------------ 样式

pub fn apply(ctx: &egui::Context, light: bool) {
    let p = Palette::of(light);
    ctx.set_theme(if light {
        egui::ThemePreference::Light
    } else {
        egui::ThemePreference::Dark
    });
    ctx.send_viewport_cmd(egui::ViewportCommand::SetTheme(if light {
        egui::SystemTheme::Light
    } else {
        egui::SystemTheme::Dark
    }));

    let mut style = (*ctx.style()).clone();
    style.visuals = visuals(&p);
    style.spacing = spacing(&p, style.spacing.scroll);
    style.text_styles.insert(
        egui::TextStyle::Heading,
        FontId::new(24.0, FontFamily::Name("display".into())),
    );
    style
        .text_styles
        .insert(egui::TextStyle::Body, FontId::proportional(14.0));
    style
        .text_styles
        .insert(egui::TextStyle::Button, FontId::proportional(14.0));
    style
        .text_styles
        .insert(egui::TextStyle::Small, FontId::proportional(12.0));
    style
        .text_styles
        .insert(egui::TextStyle::Monospace, FontId::monospace(12.0));
    ctx.set_style(style);
}

fn visuals(p: &Palette) -> egui::Visuals {
    use egui::style::{WidgetVisuals, Widgets};

    let mut v = if p.dark {
        egui::Visuals::dark()
    } else {
        egui::Visuals::light()
    };
    let radius = CornerRadius::same(14);
    v.dark_mode = p.dark;
    v.panel_fill = p.panel;
    v.window_fill = p.card;
    v.window_stroke = Stroke::new(1.0_f32, p.stroke);
    v.window_corner_radius = CornerRadius::same(22);
    v.window_shadow = Shadow {
        offset: [0, 6],
        blur: 22,
        spread: 0,
        color: Color32::from_black_alpha(if p.dark { 72 } else { 20 }),
    };
    v.popup_shadow = v.window_shadow;
    v.menu_corner_radius = CornerRadius::same(16);
    v.extreme_bg_color = p.input;
    v.faint_bg_color = p.card;
    v.code_bg_color = p.card_hover;
    v.hyperlink_color = p.accent;
    v.selection.bg_fill = p.accent_soft;
    v.selection.stroke = Stroke::new(1.0_f32, p.accent);
    v.button_frame = true;
    v.striped = false;
    v.slider_trailing_fill = true;

    v.widgets = Widgets {
        noninteractive: WidgetVisuals {
            bg_fill: p.card,
            weak_bg_fill: p.card,
            bg_stroke: Stroke::new(1.0_f32, p.stroke),
            corner_radius: CornerRadius::same(18),
            fg_stroke: Stroke::new(1.0_f32, p.text),
            expansion: 0.0,
        },
        inactive: WidgetVisuals {
            bg_fill: p.button,
            weak_bg_fill: p.button,
            bg_stroke: Stroke::NONE,
            corner_radius: radius,
            fg_stroke: Stroke::new(1.0_f32, p.text),
            expansion: 0.0,
        },
        hovered: WidgetVisuals {
            bg_fill: p.card_hover,
            weak_bg_fill: p.card_hover,
            bg_stroke: Stroke::new(1.0_f32, p.stroke_strong),
            corner_radius: radius,
            fg_stroke: Stroke::new(1.0_f32, p.text),
            expansion: 0.0,
        },
        active: WidgetVisuals {
            bg_fill: p.accent_soft,
            weak_bg_fill: p.accent_soft,
            bg_stroke: Stroke::new(1.0_f32, p.accent),
            corner_radius: radius,
            fg_stroke: Stroke::new(1.0_f32, p.accent),
            expansion: 0.0,
        },
        open: WidgetVisuals {
            bg_fill: p.card_hover,
            weak_bg_fill: p.card_hover,
            bg_stroke: Stroke::new(1.0_f32, p.stroke_strong),
            corner_radius: radius,
            fg_stroke: Stroke::new(1.0_f32, p.text),
            expansion: 0.0,
        },
    };
    v
}

fn spacing(_p: &Palette, mut scroll: egui::style::ScrollStyle) -> egui::Spacing {
    scroll.floating = true;
    scroll.bar_width = 10.0;
    scroll.floating_width = 5.0;
    scroll.handle_min_length = 44.0;
    scroll.bar_inner_margin = 4.0;
    scroll.dormant_handle_opacity = 0.0;
    scroll.active_handle_opacity = 0.35;
    scroll.interact_handle_opacity = 0.75;
    scroll.dormant_background_opacity = 0.0;
    scroll.active_background_opacity = 0.0;
    scroll.interact_background_opacity = 0.12;
    egui::Spacing {
        item_spacing: vec2(10.0, 8.0),
        button_padding: vec2(16.0, 8.0),
        interact_size: vec2(44.0, 34.0),
        slider_width: 120.0,
        slider_rail_height: 4.0,
        combo_width: 150.0,
        text_edit_width: 300.0,
        indent: 18.0,
        scroll,
        ..Default::default()
    }
}

// ------------------------------------------------------------------ 通用文字

pub fn title_rich(text: impl Into<String>, size: f32) -> RichText {
    RichText::new(text).font(display(size))
}

pub fn page_title(ui: &mut Ui, title: &str, subtitle: &str) {
    let p = Palette::for_ui(ui);
    ui.vertical(|ui| {
        ui.label(RichText::new(title).font(display(26.0)).color(p.text));
        if !subtitle.is_empty() {
            ui.add_space(1.0);
            ui.label(RichText::new(subtitle).size(12.5).color(p.weak));
        }
    });
}

pub fn section_title(ui: &mut Ui, title: &str) {
    let p = Palette::for_ui(ui);
    ui.add_space(18.0);
    ui.horizontal(|ui| {
        let (bar, _) = ui.allocate_exact_size(vec2(4.0, 16.0), Sense::hover());
        ui.painter()
            .rect_filled(bar, CornerRadius::same(2), p.accent);
        ui.add_space(2.0);
        ui.label(RichText::new(title).font(display(17.0)).color(p.text));
    });
    ui.add_space(8.0);
}

// ------------------------------------------------------------------ 自绘控件

/// 统一的自绘图标。
#[derive(Clone, Copy)]
pub enum Icon {
    Home,
    Rank,
    Search,
    Heart,
    Cloud,
    Settings,
    Prev,
    Next,
    Play,
    Pause,
    Volume,
    Queue,
    Lyrics,
    Video,
    /// 跨设备：显示器 + 手机
    Device,
    Edit,
    Mail,
    Lock,
    Refresh,
    Eye,
    EyeOff,
    Close,
    Plus,
    /// 标题栏：最小化
    Minimize,
    /// 标题栏：最大化（方框）
    Maximize,
    /// 标题栏：还原（两层方框）
    Restore,
}

pub fn paint_icon(painter: &egui::Painter, rect: Rect, icon: Icon, color: Color32) {
    let c = rect.center();
    let s = rect.width().min(rect.height());
    let stroke = Stroke::new((s * 0.085).clamp(1.4, 2.2), color);
    let pt = |x: f32, y: f32| pos2(c.x + x * s, c.y + y * s);

    match icon {
        Icon::Home => {
            painter.line_segment([pt(-0.40, -0.02), pt(0.0, -0.34)], stroke);
            painter.line_segment([pt(0.0, -0.34), pt(0.40, -0.02)], stroke);
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.31, -0.06), pt(0.31, 0.34)),
                CornerRadius::same(2),
                stroke,
                StrokeKind::Middle,
            );
        }
        Icon::Rank => {
            let bars = [(-0.24, 0.24), (0.0, 0.44), (0.24, 0.33)];
            let bar_stroke = Stroke::new(stroke.width.max(2.0), color);
            for (x, h) in bars {
                painter.line_segment([pt(x, 0.32), pt(x, 0.32 - h)], bar_stroke);
            }
        }
        Icon::Search => {
            painter.circle_stroke(pt(-0.08, -0.08), s * 0.25, stroke);
            painter.line_segment([pt(0.12, 0.12), pt(0.32, 0.32)], stroke);
        }
        Icon::Heart => {
            painter.add(Shape::line(
                vec![
                    pt(0.0, 0.31),
                    pt(-0.30, 0.03),
                    pt(-0.33, -0.15),
                    pt(-0.24, -0.29),
                    pt(-0.10, -0.34),
                    pt(0.0, -0.22),
                    pt(0.10, -0.34),
                    pt(0.24, -0.29),
                    pt(0.33, -0.15),
                    pt(0.30, 0.03),
                    pt(0.0, 0.31),
                ],
                stroke,
            ));
        }
        Icon::Cloud => {
            painter.add(Shape::line(
                vec![
                    pt(-0.28, 0.21),
                    pt(-0.34, 0.14),
                    pt(-0.36, 0.04),
                    pt(-0.32, -0.08),
                    pt(-0.22, -0.17),
                    pt(-0.09, -0.21),
                    pt(0.04, -0.19),
                    pt(0.15, -0.13),
                    pt(0.22, -0.04),
                    pt(0.29, 0.0),
                    pt(0.34, 0.09),
                    pt(0.29, 0.21),
                    pt(-0.28, 0.21),
                ],
                stroke,
            ));
        }
        Icon::Settings => {
            painter.circle_stroke(c, s * 0.22, stroke);
            painter.circle_stroke(c, s * 0.08, stroke);
            for i in 0..8 {
                let a = i as f32 * std::f32::consts::TAU / 8.0;
                let (sin, cos) = a.sin_cos();
                painter.line_segment(
                    [
                        pos2(c.x + cos * s * 0.28, c.y + sin * s * 0.28),
                        pos2(c.x + cos * s * 0.37, c.y + sin * s * 0.37),
                    ],
                    stroke,
                );
            }
        }
        Icon::Prev => {
            painter.add(Shape::convex_polygon(
                vec![pt(0.14, -0.20), pt(0.14, 0.20), pt(-0.16, 0.0)],
                color,
                Stroke::NONE,
            ));
            painter.rect_filled(
                Rect::from_center_size(pt(-0.23, 0.0), vec2(s * 0.055, s * 0.40)),
                CornerRadius::same(1),
                color,
            );
        }
        Icon::Next => {
            painter.add(Shape::convex_polygon(
                vec![pt(-0.14, -0.20), pt(-0.14, 0.20), pt(0.16, 0.0)],
                color,
                Stroke::NONE,
            ));
            painter.rect_filled(
                Rect::from_center_size(pt(0.23, 0.0), vec2(s * 0.055, s * 0.40)),
                CornerRadius::same(1),
                color,
            );
        }
        Icon::Play => {
            painter.add(Shape::convex_polygon(
                vec![pt(-0.16, -0.22), pt(-0.16, 0.22), pt(0.23, 0.0)],
                color,
                Stroke::NONE,
            ));
        }
        Icon::Pause => {
            for x in [-0.11, 0.11] {
                painter.rect_filled(
                    Rect::from_center_size(pt(x, 0.0), vec2(s * 0.13, s * 0.42)),
                    CornerRadius::same(1),
                    color,
                );
            }
        }
        Icon::Volume => {
            painter.add(Shape::convex_polygon(
                vec![
                    pt(-0.32, -0.09),
                    pt(-0.13, -0.09),
                    pt(0.02, -0.24),
                    pt(0.02, 0.24),
                    pt(-0.13, 0.09),
                    pt(-0.32, 0.09),
                ],
                color,
                Stroke::NONE,
            ));
            for radius in [0.16_f32, 0.27] {
                let mut arc = Vec::new();
                for i in 0..=12 {
                    let a = -0.95 + 1.9 * i as f32 / 12.0;
                    arc.push(pt(0.03 + radius * a.cos(), radius * a.sin()));
                }
                painter.add(Shape::line(arc, Stroke::new(stroke.width, color)));
            }
        }
        Icon::Queue => {
            for y in [-0.18_f32, 0.0, 0.18] {
                painter.circle_filled(pt(-0.30, y), s * 0.045, color);
                painter.line_segment(
                    [pt(-0.20, y), pt(0.30, y)],
                    Stroke::new(stroke.width, color),
                );
            }
        }
        Icon::Lyrics => {
            painter.circle_filled(pt(-0.05, 0.15), s * 0.13, color);
            painter.rect_filled(
                Rect::from_min_max(pt(0.05, -0.28), pt(0.11, 0.16)),
                CornerRadius::same(1),
                color,
            );
            painter.add(Shape::convex_polygon(
                vec![pt(0.11, -0.28), pt(0.31, -0.17), pt(0.11, -0.10)],
                color,
                Stroke::NONE,
            ));
        }
        Icon::Video => {
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.36, -0.25), pt(0.36, 0.25)),
                CornerRadius::same(3),
                stroke,
                StrokeKind::Middle,
            );
            painter.add(Shape::convex_polygon(
                vec![pt(-0.10, -0.15), pt(-0.10, 0.15), pt(0.16, 0.0)],
                color,
                Stroke::NONE,
            ));
        }
        Icon::Device => {
            // 显示器 + 手机：跨设备
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.36, -0.26), pt(0.12, 0.12)),
                CornerRadius::same(2),
                stroke,
                StrokeKind::Middle,
            );
            painter.line_segment([pt(-0.12, 0.12), pt(-0.12, 0.22)], stroke);
            painter.line_segment([pt(-0.24, 0.22), pt(0.0, 0.22)], stroke);
            painter.rect_stroke(
                Rect::from_min_max(pt(0.18, -0.04), pt(0.36, 0.30)),
                CornerRadius::same(2),
                stroke,
                StrokeKind::Middle,
            );
        }
        Icon::Edit => {
            painter.add(Shape::line(
                vec![
                    pt(-0.29, 0.18),
                    pt(-0.36, 0.34),
                    pt(-0.20, 0.29),
                    pt(0.25, -0.23),
                    pt(0.15, -0.33),
                    pt(-0.29, 0.18),
                ],
                stroke,
            ));
            painter.line_segment([pt(0.15, -0.33), pt(0.25, -0.23)], stroke);
        }
        Icon::Mail => {
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.31, -0.20), pt(0.31, 0.22)),
                CornerRadius::same(2),
                stroke,
                StrokeKind::Middle,
            );
            painter.line_segment([pt(-0.27, -0.15), pt(0.0, 0.06)], stroke);
            painter.line_segment([pt(0.0, 0.06), pt(0.27, -0.15)], stroke);
        }
        Icon::Lock => {
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.25, 0.0), pt(0.25, 0.30)),
                CornerRadius::same(3),
                stroke,
                StrokeKind::Middle,
            );
            let mut shackle = Vec::new();
            for i in 0..=16 {
                let a = std::f32::consts::PI + std::f32::consts::PI * i as f32 / 16.0;
                shackle.push(pt(0.18 * a.cos(), -0.02 + 0.18 * a.sin()));
            }
            painter.add(Shape::line(shackle, stroke));
        }
        Icon::Refresh => {
            let mut arc = Vec::new();
            for i in 0..=22 {
                let a = -1.1 + std::f32::consts::TAU * 0.76 * i as f32 / 22.0;
                arc.push(pt(0.26 * a.cos(), 0.26 * a.sin()));
            }
            painter.add(Shape::line(arc.clone(), stroke));
            let tip = arc[arc.len() - 1];
            painter.line_segment([tip, pos2(tip.x - 0.14 * s, tip.y - 0.02 * s)], stroke);
            painter.line_segment([tip, pos2(tip.x - 0.02 * s, tip.y + 0.14 * s)], stroke);
        }
        Icon::Close => {
            painter.line_segment([pt(-0.18, -0.18), pt(0.18, 0.18)], stroke);
            painter.line_segment([pt(0.18, -0.18), pt(-0.18, 0.18)], stroke);
        }
        Icon::Eye | Icon::EyeOff => {
            let eye = vec![
                pt(-0.28, 0.0),
                pt(-0.20, -0.10),
                pt(-0.08, -0.16),
                pt(0.08, -0.16),
                pt(0.20, -0.10),
                pt(0.28, 0.0),
                pt(0.20, 0.10),
                pt(0.08, 0.16),
                pt(-0.08, 0.16),
                pt(-0.20, 0.10),
                pt(-0.28, 0.0),
            ];
            painter.add(Shape::line(eye, stroke));
            painter.circle_filled(c, s * 0.075, color);
            if matches!(icon, Icon::EyeOff) {
                painter.line_segment([pt(-0.24, 0.22), pt(0.24, -0.22)], stroke);
            }
        }
        Icon::Plus => {
            painter.line_segment([pt(-0.20, 0.0), pt(0.20, 0.0)], stroke);
            painter.line_segment([pt(0.0, -0.20), pt(0.0, 0.20)], stroke);
        }
        Icon::Minimize => {
            painter.line_segment([pt(-0.22, 0.12), pt(0.22, 0.12)], stroke);
        }
        Icon::Maximize => {
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.22, -0.22), pt(0.22, 0.22)),
                CornerRadius::same(2),
                stroke,
                StrokeKind::Middle,
            );
        }
        Icon::Restore => {
            // 后面的大框（左下部分被前面的小框遮住）
            painter.line_segment([pt(-0.24, -0.10), pt(-0.24, 0.24)], stroke);
            painter.line_segment([pt(-0.24, 0.24), pt(0.10, 0.24)], stroke);
            painter.line_segment([pt(-0.24, -0.10), pt(-0.10, -0.10)], stroke);
            // 前面的小框
            painter.rect_stroke(
                Rect::from_min_max(pt(-0.10, -0.24), pt(0.24, 0.10)),
                CornerRadius::same(2),
                stroke,
                StrokeKind::Middle,
            );
        }
    }
}

/// 左侧导航项：圆角悬停底 + 选中时左侧 Apple 蓝指示条。
pub fn nav_item(ui: &mut Ui, icon: Icon, label: &str, selected: bool) -> Response {
    let p = Palette::for_ui(ui);
    let width = ui.available_width();
    let (rect, response) = ui.allocate_exact_size(vec2(width, 42.0), Sense::click());
    let radius = CornerRadius::same(14);
    let painter = ui.painter();

    if selected {
        painter.rect_filled(rect, radius, p.accent_soft);
        painter.rect_filled(
            Rect::from_center_size(pos2(rect.left() + 1.0, rect.center().y), vec2(3.0, 18.0)),
            CornerRadius::same(2),
            p.accent,
        );
    } else if response.hovered() {
        painter.rect_filled(rect, radius, p.hover());
    }

    let color = if selected {
        p.accent
    } else if response.hovered() {
        p.text
    } else {
        p.text.gamma_multiply(0.78)
    };
    paint_icon(
        painter,
        Rect::from_center_size(pos2(rect.left() + 28.0, rect.center().y), Vec2::splat(19.0)),
        icon,
        color,
    );
    painter.text(
        pos2(rect.left() + 48.0, rect.center().y),
        Align2::LEFT_CENTER,
        label,
        FontId::proportional(14.5),
        color,
    );
    response
}

/// 方形的图标按钮（播放器、面板开关等）。
pub fn icon_button(ui: &mut Ui, icon: Icon, size: f32, active: bool) -> Response {
    let p = Palette::for_ui(ui);
    let (rect, response) = ui.allocate_exact_size(Vec2::splat(size), Sense::click());
    let bg = if active {
        p.accent_soft
    } else if response.hovered() {
        p.hover()
    } else {
        Color32::TRANSPARENT
    };
    if bg != Color32::TRANSPARENT {
        ui.painter()
            .rect_filled(rect, CornerRadius::same((size * 0.30) as u8), bg);
    }
    let color = if active {
        p.accent
    } else if response.hovered() {
        p.text
    } else {
        p.text.gamma_multiply(0.78)
    };
    paint_icon(
        ui.painter(),
        Rect::from_center_size(rect.center(), Vec2::splat(size * 0.54)),
        icon,
        color,
    );
    response
}

/// 标题栏右侧的窗口控制按钮（最小化 / 最大化 / 关闭）。
///
/// 与 `icon_button` 不同：这里是直角矩形、宽度固定，悬停时整块铺满底色；
/// 关闭按钮悬停时铺红色（与 Windows 习惯一致）。
pub fn title_bar_button(ui: &mut Ui, icon: Icon, is_close: bool) -> Response {
    let p = Palette::for_ui(ui);
    let (rect, response) = ui.allocate_exact_size(Vec2::new(46.0, 32.0), Sense::click());
    let (bg, color) = if is_close {
        if response.hovered() {
            (SYSTEM_RED, Color32::WHITE)
        } else {
            (Color32::TRANSPARENT, p.weak)
        }
    } else if response.hovered() {
        (p.hover(), p.text)
    } else {
        (Color32::TRANSPARENT, p.weak)
    };
    if bg != Color32::TRANSPARENT {
        ui.painter().rect_filled(rect, CornerRadius::same(6), bg);
    }
    paint_icon(
        ui.painter(),
        Rect::from_center_size(rect.center(), Vec2::splat(15.0)),
        icon,
        color,
    );
    response
}

/// 圆形主播放按钮。
pub fn play_button(ui: &mut Ui, playing: bool, enabled: bool) -> Response {
    let p = Palette::for_ui(ui);
    let (rect, response) = ui.allocate_exact_size(Vec2::splat(46.0), Sense::click());
    let fill = if !enabled {
        p.accent_alpha(90)
    } else if response.hovered() {
        p.accent_hover
    } else {
        p.accent
    };
    ui.painter().circle_filled(rect.center(), 23.0, fill);
    paint_icon(
        ui.painter(),
        Rect::from_center_size(rect.center(), Vec2::splat(22.0)),
        if playing { Icon::Pause } else { Icon::Play },
        Color32::WHITE,
    );
    response
}

/// 实体主按钮（如「播放全部」「登录」）。
pub fn accent_button(ui: &mut Ui, text: &str) -> Response {
    let p = Palette::for_ui(ui);
    let galley =
        ui.fonts(|f| f.layout_no_wrap(text.to_owned(), FontId::proportional(13.5), Color32::WHITE));
    let size = vec2(galley.size().x + 30.0, 32.0);
    let (rect, response) = ui.allocate_exact_size(size, Sense::click());
    let fill = if response.hovered() {
        p.accent_hover
    } else {
        p.accent
    };
    ui.painter().rect_filled(rect, CornerRadius::same(16), fill);
    ui.painter()
        .galley(rect.center() - galley.size() * 0.5, galley, Color32::WHITE);
    response
}

/// 胶囊开关；点击时切换值并返回是否发生变化。
pub fn toggle(ui: &mut Ui, value: &mut bool) -> bool {
    let p = Palette::for_ui(ui);
    let (rect, response) = ui.allocate_exact_size(vec2(40.0, 22.0), Sense::click());
    let changed = response.clicked();
    if changed {
        *value = !*value;
    }
    let on = *value;
    let track = Rect::from_center_size(rect.center(), vec2(40.0, 22.0));
    ui.painter().rect_filled(
        track,
        CornerRadius::same(11),
        if on { p.accent } else { p.stroke_strong },
    );
    let knob_x = if on {
        track.right() - 11.0
    } else {
        track.left() + 11.0
    };
    ui.painter().circle_filled(
        pos2(knob_x, track.center().y),
        8.0,
        if response.hovered() {
            Color32::WHITE
        } else {
            Color32::from_rgb(245, 245, 248)
        },
    );
    if response.hovered() {
        ui.ctx().set_cursor_icon(egui::CursorIcon::PointingHand);
    }
    changed
}

pub struct BarResponse {
    pub response: Response,
    /// 用户点击 / 拖动时返回新的比例（0..=1）。
    pub value: Option<f64>,
}

/// 细长的进度 / 音量条。
pub fn progress_bar(ui: &mut Ui, width: f32, fraction: f64) -> BarResponse {
    let p = Palette::for_ui(ui);
    let (rect, response) = ui.allocate_exact_size(vec2(width, 18.0), Sense::click_and_drag());
    let track = Rect::from_center_size(rect.center(), vec2(width, 4.0));
    ui.painter()
        .rect_filled(track, CornerRadius::same(2), p.stroke);

    let active = response.hovered() || response.dragged();
    let mut frac = fraction.clamp(0.0, 1.0) as f32;
    let mut value = None;
    if response.dragged() || response.clicked() {
        if let Some(pos) = response.interact_pointer_pos() {
            frac = ((pos.x - track.left()) / track.width()).clamp(0.0, 1.0);
            value = Some(frac as f64);
        }
    }

    let fill = Rect::from_min_size(track.min, vec2(track.width() * frac, track.height()));
    ui.painter()
        .rect_filled(fill, CornerRadius::same(2), p.accent);
    let knob = if active { 6.0 } else { 4.0 };
    ui.painter().circle_filled(
        pos2(track.left() + track.width() * frac, track.center().y),
        knob,
        p.accent,
    );
    if active {
        ui.ctx().set_cursor_icon(egui::CursorIcon::PointingHand);
    }
    BarResponse { response, value }
}

/// 分段选择器（网易云 / QQ音乐 / 酷狗）。
pub fn segmented(ui: &mut Ui, current: &mut String, options: &[(&str, &str)]) -> bool {
    let p = Palette::for_ui(ui);
    let widths: Vec<f32> = options
        .iter()
        .map(|(_, label)| (label.chars().count() as f32 * 14.0 + 26.0).max(62.0))
        .collect();
    let total: f32 = widths.iter().sum::<f32>() + options.len() as f32 * 4.0 + 4.0;
    let (rect, _) = ui.allocate_exact_size(vec2(total, 36.0), Sense::hover());
    let painter = ui.painter().clone();
    painter.rect_filled(rect, CornerRadius::same(10), p.card);
    painter.rect_stroke(
        rect,
        CornerRadius::same(10),
        Stroke::new(1.0_f32, p.stroke),
        StrokeKind::Inside,
    );

    let mut changed = false;
    let mut x = rect.left() + 4.0;
    for (index, (key, label)) in options.iter().enumerate() {
        let width = widths[index];
        let item = Rect::from_min_size(pos2(x, rect.center().y - 14.0), vec2(width, 28.0));
        let selected = current == key;
        let response = ui.interact(item, ui.id().with(("seg", *key)), Sense::click());
        if selected {
            painter.rect_filled(item, CornerRadius::same(7), p.accent);
        } else if response.hovered() {
            painter.rect_filled(item, CornerRadius::same(7), p.hover());
        }
        let color = if selected {
            Color32::WHITE
        } else if response.hovered() {
            p.text
        } else {
            p.weak
        };
        painter.text(
            item.center(),
            Align2::CENTER_CENTER,
            *label,
            FontId::proportional(13.0),
            color,
        );
        if response.clicked() && !selected {
            *current = (*key).to_string();
            changed = true;
        }
        x += width + 4.0;
    }
    changed
}

/// 卡片容器：圆角、细描边、内边距。
pub fn card(ui: &mut Ui, add: impl FnOnce(&mut Ui)) -> Response {
    let p = Palette::for_ui(ui);
    let width = ui.available_width();
    let response = Frame::new()
        .fill(p.card)
        .corner_radius(14)
        .stroke(Stroke::new(1.0_f32, p.stroke))
        .inner_margin(Margin::symmetric(18, 14))
        .show(ui, |ui| {
            ui.set_min_width((width - 36.0).max(0.0));
            add(ui);
        });
    response.response
}

/// 圆角封面；没有纹理时绘制音符占位。
pub fn paint_cover(
    ui: &Ui,
    rect: Rect,
    corner: u8,
    texture: Option<egui::TextureId>,
    palette: &Palette,
) {
    let painter = ui.painter();
    painter.rect_filled(rect, CornerRadius::same(corner), palette.button);
    if let Some(id) = texture {
        egui::Image::new(egui::load::SizedTexture::new(id, rect.size()))
            .corner_radius(corner)
            .paint_at(ui, rect);
    } else {
        painter.text(
            rect.center(),
            Align2::CENTER_CENTER,
            "♪",
            FontId::proportional((rect.height() * 0.34).clamp(12.0, 40.0)),
            palette.weak,
        );
    }
}
