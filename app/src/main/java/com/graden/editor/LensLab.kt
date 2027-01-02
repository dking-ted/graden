package com.graden.editor

// Lens Lab: ten lens simulations, built on the Lens engine (LensFx / LensGl) so they share its keyframes, undo, preview and
// export. Each one sets the camera and lens numbers the geometry pass already understands (zoom, squeeze, distortion,
// dolly) and the optics the second pass draws (focus blur, bokeh, glow, streaks, diffusion); see [LensLabEval].

/** A named set of values for one lens. */
class LensPreset(val name: String, val values: Map<String, Float>)

object LensLab {
    private fun f(key: String, label: String, min: Float, max: Float, def: Float, digits: Int = 2, unit: String = "", showIf: ((LensEffect) -> Boolean)? = null) =
        LensSpec(key, label, min, max, def, digits, unit, null, false, showIf)

    private fun c(key: String, label: String, choices: List<String>, def: Int = 0, showIf: ((LensEffect) -> Boolean)? = null) =
        LensSpec(key, label, 0f, (choices.size - 1).toFloat(), def.toFloat(), 0, "", choices, false, showIf)

    private val INTENSITY = f("intensity", "Intensity", 0f, 1f, 1f)
    private fun fx() = f("fx", "Focus X", 0f, 1f, 0.5f)
    private fun fy() = f("fy", "Focus Y", 0f, 1f, 0.5f)
    private fun focusOn() = c("focusMode", "Focus on", listOf("Point", "Near", "Far", "AI", "Off", "Rack"))
    private fun pull() = f("pull", "Rack: far ↔ near", 0f, 1f, 1f, showIf = { it.param("focusMode").base.toInt() == LensScan.FOCUS_RACK })
    private fun pickAt() = LensSpec("pickAt", "Pick subject at", 0f, 0f, 0f, 2, "s", null, true) { it.param("focusMode").base.toInt() == LensScan.FOCUS_SUBJECT }
    private fun p(vararg v: Pair<String, Float>) = mapOf(*v)

    val KINDS: List<LensKind> = listOf(
        LensKind("anamorphic", "Anamorphic", LensKinds.GROUP_LAB,
            "Squeezed-lens look: the picture is stretched wide (desqueeze) or narrowed (squeeze), highlights become horizontal ovals, bright lights streak sideways and bloom. Bokeh uses the depth map when the clip has one; otherwise a round area around the focus point stays sharp (2D approximation).",
            listOf(
                INTENSITY, c("profile", "Squeeze", listOf("1.33×", "1.5×", "1.8×", "2.0×"), 1), c("mode", "Mode", listOf("Desqueeze (wider)", "Squeeze (narrower)")),
                c("crop", "Cinema frame", listOf("Off", "2.39:1", "2.55:1", "2.0:1", "1.85:1"), 1), f("bars", "Bar size", 0f, 1f, 1f),
                f("bokeh", "Oval bokeh", 0f, 1f, 0.5f), focusOn(), pull(), pickAt(), fx(), fy(),
                f("streak", "Light streaks", 0f, 1f, 0.5f), f("streakLen", "Streak length", 0f, 1f, 0.5f), c("tint", "Streak colour", listOf("Blue", "Neutral")),
                f("bloom", "Highlight bloom", 0f, 1f, 0.35f), f("edge", "Edge distortion", 0f, 1f, 0.3f), f("ca", "Horizontal fringing", 0f, 1f, 0.25f),
                f("focus", "Focus distance", 0f, 1f, 0.5f), f("breathing", "Focus breathing", 0f, 1f, 0.3f), f("soft", "Optical softness", 0f, 1f, 0.2f),
            ),
            listOf(
                LensPreset("1.33×", p("profile" to 0f, "streak" to 0.25f, "bloom" to 0.25f, "bokeh" to 0.35f, "edge" to 0.2f, "ca" to 0.15f, "streakLen" to 0.35f)),
                LensPreset("1.5×", p("profile" to 1f, "streak" to 0.5f, "bloom" to 0.35f, "bokeh" to 0.5f, "edge" to 0.3f, "ca" to 0.25f, "streakLen" to 0.5f)),
                LensPreset("1.8×", p("profile" to 2f, "streak" to 0.65f, "bloom" to 0.45f, "bokeh" to 0.6f, "edge" to 0.4f, "ca" to 0.3f, "streakLen" to 0.6f)),
                LensPreset("2.0×", p("profile" to 3f, "streak" to 0.8f, "bloom" to 0.55f, "bokeh" to 0.75f, "edge" to 0.5f, "ca" to 0.4f, "streakLen" to 0.75f)),
            ), true),
        LensKind("vintage", "Vintage cinema", LensKinds.GROUP_LAB,
            "An old cinema lens: soft, low in micro-contrast, with halation round highlights, veiling glare, gentle distortion, bubble-edged bokeh and fringing. Each profile has its own character. Focus blur uses the depth map when there is one, else a round 2D area.",
            listOf(
                INTENSITY, c("profile", "Profile", listOf("Golden Era", "Silver Haze", "Bubble Glass", "Worn Coating")),
                f("soft", "Optical softness", 0f, 1f, 0.5f), f("halation", "Halation", 0f, 1f, 0.5f), f("veil", "Veiling glare", 0f, 1f, 0.3f),
                f("distortion", "Distortion", 0f, 1f, 0.3f), f("edge", "Edge softness", 0f, 1f, 0.4f), f("bokeh", "Vintage bokeh", 0f, 1f, 0.4f), focusOn(), pull(), pickAt(), fx(), fy(),
                f("ca", "Fringing", 0f, 1f, 0.25f), f("micro", "Micro-contrast loss", 0f, 1f, 0.4f), f("rolloff", "Highlight roll-off", 0f, 1f, 0.5f),
                f("imperf", "Imperfections", 0f, 1f, 0.3f),
            ),
            listOf(
                LensPreset("Golden Era", p("profile" to 0f, "soft" to 0.45f, "halation" to 0.55f, "veil" to 0.3f, "bokeh" to 0.4f, "rolloff" to 0.55f, "imperf" to 0.2f)),
                LensPreset("Silver Haze", p("profile" to 1f, "soft" to 0.6f, "halation" to 0.35f, "veil" to 0.55f, "micro" to 0.6f, "rolloff" to 0.4f, "imperf" to 0.3f)),
                LensPreset("Bubble Glass", p("profile" to 2f, "soft" to 0.35f, "halation" to 0.25f, "bokeh" to 0.85f, "edge" to 0.5f, "imperf" to 0.4f)),
                LensPreset("Worn Coating", p("profile" to 3f, "soft" to 0.55f, "halation" to 0.7f, "veil" to 0.7f, "micro" to 0.55f, "imperf" to 0.75f, "ca" to 0.4f)),
            ), true),
        LensKind("ultrawide", "Ultra-wide", LensKinds.GROUP_LAB,
            "A rectilinear wide-angle view: the centre is pushed away and the edges are stretched, with optional barrel distortion and softer edges. The picture is re-projected, so no black borders; it cannot show anything outside the original frame, except by Expand, which mirrors the picture's own edge (an approximation).",
            listOf(
                INTENSITY, f("fov", "Wide-angle", 0f, 1f, 0.5f), f("barrel", "Barrel distortion", 0f, 1f, 0.15f), f("stretch", "Edge stretching", 0f, 1f, 0.3f),
                f("expand", "Expand view", 0f, 1f, 0f), f("edge", "Edge softness", 0f, 1f, 0.3f), f("vig", "Vignette", 0f, 1f, 0.15f),
            ),
            listOf(
                LensPreset("16 mm", p("fov" to 0.35f, "barrel" to 0.1f, "stretch" to 0.25f, "edge" to 0.2f)),
                LensPreset("12 mm", p("fov" to 0.6f, "barrel" to 0.25f, "stretch" to 0.45f, "edge" to 0.3f)),
                LensPreset("9 mm", p("fov" to 0.85f, "barrel" to 0.4f, "stretch" to 0.7f, "edge" to 0.45f, "vig" to 0.25f)),
            ), false),
        LensKind("telephoto", "Telephoto", LensKinds.GROUP_LAB,
            "A long lens: a narrower view, a shallow depth of field and a compressed background. With a depth map (Cinema DOF analysis) near and far are rescaled by their distance; without one the background is magnified outside a round area round the subject, which is only an approximation of real compression.",
            listOf(
                INTENSITY, f("focal", "Focal length", 1f, 6f, 2.5f, 1, "×"), f("compress", "Background compression", 0f, 1f, 0.6f), f("dof", "Depth of field", 0f, 1f, 0.6f),
                c("follow", "Camera", listOf("I place it", "Follows AI subject")), f("posX", "Camera X", 0f, 1f, 0.5f), f("posY", "Camera Y", 0f, 1f, 0.5f),
                focusOn(), pull(), pickAt(), fx(), fy(), f("edge", "Edge softness", 0f, 1f, 0.15f), f("focus", "Focus distance", 0f, 1f, 0.5f), f("breathing", "Focus breathing", 0f, 1f, 0.2f),
            ),
            listOf(
                LensPreset("85 mm", p("focal" to 1.7f, "compress" to 0.4f, "dof" to 0.45f)),
                LensPreset("135 mm", p("focal" to 2.6f, "compress" to 0.6f, "dof" to 0.6f)),
                LensPreset("200 mm", p("focal" to 3.8f, "compress" to 0.75f, "dof" to 0.75f)),
                LensPreset("400 mm", p("focal" to 5.5f, "compress" to 0.9f, "dof" to 0.9f)),
            ), true),
        LensKind("macro", "Macro", LensKinds.GROUP_LAB,
            "Close-up magnification about the focus point, with a very thin plane of focus that falls away quickly, big bokeh and sharpened fine detail. Uses the depth map to find the focus plane when there is one; otherwise a small round area stays sharp (2D approximation).",
            listOf(
                INTENSITY, f("mag", "Magnification", 1f, 6f, 2.2f, 1, "×"), focusOn(), pull(), pickAt(), fx(), fy(), f("offset", "Focus plane", -0.4f, 0.4f, 0f),
                f("band", "Focus thickness", 0.01f, 0.4f, 0.1f), f("fall", "Fall-off", 0f, 1f, 0.5f), f("blur", "Bokeh", 0f, 1f, 0.7f),
                f("sharp", "Detail sharpening", 0f, 1f, 0.4f), f("edge", "Edge softness", 0f, 1f, 0.25f),
            ),
            listOf(
                LensPreset("Close-up", p("mag" to 1.8f, "band" to 0.16f, "blur" to 0.5f)),
                LensPreset("Insect", p("mag" to 3f, "band" to 0.08f, "blur" to 0.75f)),
                LensPreset("Extreme", p("mag" to 5f, "band" to 0.04f, "blur" to 0.9f, "fall" to 0.3f)),
            ), true),
        LensKind("tiltshift", "Tilt-shift", LensKinds.GROUP_LAB,
            "A band (or a round area) stays sharp and the rest blurs smoothly; the perspective is tilted a little and colour and contrast lift for the miniature look. Works from the picture alone, so it needs no depth map.",
            listOf(
                INTENSITY, c("shape", "Focus region", listOf("Linear", "Radial")),
                f("pos", "Focus position", 0f, 1f, 0.5f, showIf = { it.param("shape").base < 0.5f }), f("angle", "Angle", -90f, 90f, 0f, 0, "°", showIf = { it.param("shape").base < 0.5f }),
                f("cx", "Centre X", 0f, 1f, 0.5f, showIf = { it.param("shape").base >= 0.5f }), f("cy", "Centre Y", 0f, 1f, 0.5f, showIf = { it.param("shape").base >= 0.5f }),
                f("band", "Focus width", 0f, 1f, 0.2f), f("fall", "Blur fall-off", 0f, 1f, 0.5f), f("blur", "Blur strength", 0f, 1f, 0.6f),
                f("tilt", "Perspective tilt", -1f, 1f, 0.2f), f("mini", "Miniature look", 0f, 1f, 0.4f),
            ),
            listOf(
                LensPreset("Miniature", p("shape" to 0f, "band" to 0.18f, "fall" to 0.45f, "blur" to 0.75f, "mini" to 0.7f, "tilt" to 0.25f)),
                LensPreset("Soft band", p("shape" to 0f, "band" to 0.3f, "fall" to 0.6f, "blur" to 0.4f, "mini" to 0.2f, "tilt" to 0f)),
                LensPreset("Spot", p("shape" to 1f, "band" to 0.25f, "fall" to 0.5f, "blur" to 0.7f, "mini" to 0.3f, "tilt" to 0f)),
            ), false),
        LensKind("petzval", "Petzval", LensKinds.GROUP_LAB,
            "A swirly background: blur is smeared around the focus centre while a round area stays sharp, with a little edge distortion and vintage softness. With a depth map, things at the subject's distance stay sharp even outside the round area; otherwise it is a 2D approximation.",
            listOf(
                INTENSITY, focusOn(), pull(), pickAt(), f("swirl", "Swirl", 0f, 1f, 0.7f), f("cx", "Focus centre X", 0f, 1f, 0.5f), f("cy", "Focus centre Y", 0f, 1f, 0.5f),
                f("radius", "Sharp area", 0.05f, 0.6f, 0.2f), f("sep", "Background separation", 0f, 1f, 0.7f), f("blur", "Background blur", 0f, 1f, 0.6f),
                f("radial", "Radial blur", 0f, 1f, 0.3f), f("edge", "Edge distortion", 0f, 1f, 0.3f), f("soft", "Vintage softness", 0f, 1f, 0.25f),
            ),
            listOf(
                LensPreset("Classic swirl", p("swirl" to 0.7f, "blur" to 0.6f, "radius" to 0.2f)),
                LensPreset("Gentle", p("swirl" to 0.4f, "blur" to 0.4f, "radius" to 0.25f, "soft" to 0.15f)),
                LensPreset("Strong", p("swirl" to 0.95f, "blur" to 0.8f, "radius" to 0.15f, "radial" to 0.5f)),
            ), true),
        LensKind("splitdiopter", "Split-diopter", LensKinds.GROUP_LAB,
            "Two focus regions divided by a line: each side has its own focus distance and blur, with a soft blurred seam between them. Needs the depth map to focus each side at its own distance; without one it only draws the soft seam (2D approximation).",
            listOf(
                INTENSITY, f("pos", "Split position", 0f, 1f, 0.5f), f("angle", "Split angle", -90f, 90f, 0f, 0, "°"), f("feather", "Transition", 0f, 1f, 0.15f),
                f("nearFocus", "Near side focus", 0f, 1f, 0.75f), f("farFocus", "Far side focus", 0f, 1f, 0.25f), f("band", "Focus thickness", 0.01f, 0.4f, 0.12f),
                f("blurA", "Near side blur", 0f, 1f, 0.5f), f("blurB", "Far side blur", 0f, 1f, 0.5f), f("seam", "Seam blur", 0f, 1f, 0.7f),
            ),
            listOf(
                LensPreset("Left near · right far", p("pos" to 0.45f, "angle" to 0f, "nearFocus" to 0.75f, "farFocus" to 0.25f)),
                LensPreset("Right near · left far", p("pos" to 0.55f, "angle" to 0f, "nearFocus" to 0.25f, "farFocus" to 0.75f)),
                LensPreset("Top near · bottom far", p("pos" to 0.5f, "angle" to 90f, "nearFocus" to 0.75f, "farFocus" to 0.25f)),
            ), true),
        LensKind("softfocus", "Soft focus", LensKinds.GROUP_LAB,
            "Optical diffusion, not a plain blur: a wide soft layer is mixed in while the fine detail is put back, highlights glow and bleed warmly (halation), contrast eases off, and bright areas can be kept crisp. Works from the picture alone.",
            listOf(
                INTENSITY, f("diff", "Diffusion", 0f, 1f, 0.5f), f("radius", "Spread", 0f, 1f, 0.4f), f("glow", "Highlight glow", 0f, 1f, 0.4f),
                f("halo", "Halation", 0f, 1f, 0.25f), f("contrast", "Contrast reduction", 0f, 1f, 0.25f), f("keepHi", "Highlight preservation", 0f, 1f, 0.5f),
                f("edge", "Edge softness", 0f, 1f, 0.2f), f("detail", "Fine detail kept", 0f, 1f, 0.6f),
            ),
            listOf(
                LensPreset("Subtle", p("diff" to 0.3f, "glow" to 0.25f, "halo" to 0.15f, "contrast" to 0.15f)),
                LensPreset("Classic", p("diff" to 0.5f, "glow" to 0.4f, "halo" to 0.25f, "contrast" to 0.25f)),
                LensPreset("Dreamy", p("diff" to 0.8f, "radius" to 0.6f, "glow" to 0.65f, "halo" to 0.4f, "contrast" to 0.4f, "detail" to 0.4f)),
            ), false),
        LensKind("probe", "Probe", LensKinds.GROUP_LAB,
            "An extreme close-up, wide-angle look: near things loom large, the background falls away, edges curve, and the depth of field is shallow. It re-renders the existing frame in that style. It cannot recreate a real probe lens moving through a scene. With a depth map the perspective follows real distance; otherwise a round area stays and the rest shrinks (2D approximation).",
            listOf(
                INTENSITY, f("fov", "Field of view", 0f, 1f, 0.6f), f("persp", "Perspective exaggeration", 0f, 1f, 0.6f), f("dist", "Edge distortion", 0f, 1f, 0.4f),
                f("barrel", "Barrel distortion", 0f, 1f, 0.2f), f("mag", "Magnification", 1f, 4f, 1.3f, 1, "×"), focusOn(), pull(), pickAt(), fx(), fy(),
                f("dof", "Depth of field", 0f, 1f, 0.6f), f("fall", "Focus fall-off", 0f, 1f, 0.5f), f("edge", "Edge softness", 0f, 1f, 0.3f),
            ),
            listOf(
                LensPreset("Wide probe", p("fov" to 0.6f, "persp" to 0.5f, "dist" to 0.4f, "dof" to 0.6f, "mag" to 1.1f)),
                LensPreset("Extreme probe", p("fov" to 0.85f, "persp" to 0.85f, "dist" to 0.6f, "barrel" to 0.3f, "dof" to 0.8f, "mag" to 1.5f)),
            ), true),
    )
}
