// Camera tracker, phases 1 and 2: feature tracks over a video and the camera's turn and sideways move between frames.
//
// Phase 1: Shi-Tomasi corners spread over a grid, followed by pyramidal Lucas-Kanade flow with a forward-backward
// check, replacement of lost points, and an epipolar (fundamental matrix, RANSAC) check that votes out points that do
// not move like the still scene (people, cars).
// Phase 2: for each pair of neighbouring frames, the homography and the essential matrix (RANSAC) are both fitted; the
// better explanation decides whether the camera turned in place, looked at a flat scene, or moved through depth, and
// the camera turn (and, for depth, the direction of the move, scale unknown) is recovered.
//
// It is built on OpenCV 4.10.0 (Apache-2.0): core, imgproc, video, calib3d, features2d, flann (linked statically).
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <utility>
#include <vector>

#include <opencv2/calib3d.hpp>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/video/tracking.hpp>

namespace {

enum { ST_NEW = 0, ST_TRACKED = 1, ST_ACCEPTED = 2, ST_REJECTED = 3 };
enum { M_FAILED = 0, M_ROTATION = 1, M_PLANAR = 2, M_GENERAL = 3, M_STILL = 4, M_REFERENCE = 5 };
constexpr int RES = 14;      // floats per frame in the solve output
constexpr int INFO = 16;     // floats in the solve summary
constexpr int MAX_TRACKS = 90000;

struct Track {
    int first = 0;
    std::vector<cv::Point2f> p;  // position in frame first, first + 1, ...
    bool alive = true;
    bool rejected = false;       // voted out while tracking
    bool rejSolve = false;       // voted out by the camera solve
    bool accepted = false;       // kept by the camera solve
    int bad = 0;                 // frames the epipolar check called it an outlier
    int in = 0, out = 0;         // inlier / outlier votes of the camera solve
};

struct Ct {
    int w = 0, h = 0, maxPts = 0;
    int frame = -1;
    cv::Mat prev;
    std::vector<Track> tr;
    std::vector<int> act;
    std::vector<float> sharp;
    std::vector<float> cover;
    int cols = 8, rows = 6;
    std::mutex mu;       // one thing works on the tracks at a time
    std::mutex snapMu;   // guards the picture of the newest frame the screen reads while tracking goes on
    std::vector<float> snap;
};

cv::Mat kMat(const Ct* c, double hfovDeg) {
    const double f = (c->w * 0.5) / std::tan(hfovDeg * CV_PI / 360.0);
    return (cv::Mat_<double>(3, 3) << f, 0, c->w * 0.5, 0, f, c->h * 0.5, 0, 0, 1);
}

float median(std::vector<float>& v) {
    if (v.empty()) return 0.f;
    const size_t m = v.size() / 2;
    std::nth_element(v.begin(), v.begin() + m, v.end());
    return v[m];
}

// The points that are alive in both frame i and frame j, not voted out while tracking.
void corr(const Ct* c, int i, int j, std::vector<cv::Point2f>& a, std::vector<cv::Point2f>& b, std::vector<int>& ids) {
    a.clear(); b.clear(); ids.clear();
    const int lo = std::min(i, j), hi = std::max(i, j);
    for (size_t id = 0; id < c->tr.size(); id++) {
        const Track& t = c->tr[id];
        if (t.rejected) continue;
        if (t.first > lo || t.first + (int)t.p.size() <= hi) continue;
        a.push_back(t.p[i - t.first]);
        b.push_back(t.p[j - t.first]);
        ids.push_back((int)id);
    }
}

void quat(const cv::Mat& R, float* q) {
    const double m00 = R.at<double>(0, 0), m01 = R.at<double>(0, 1), m02 = R.at<double>(0, 2);
    const double m10 = R.at<double>(1, 0), m11 = R.at<double>(1, 1), m12 = R.at<double>(1, 2);
    const double m20 = R.at<double>(2, 0), m21 = R.at<double>(2, 1), m22 = R.at<double>(2, 2);
    const double tr = m00 + m11 + m22;
    double w, x, y, z, s;
    if (tr > 0) { s = std::sqrt(tr + 1.0) * 2; w = 0.25 * s; x = (m21 - m12) / s; y = (m02 - m20) / s; z = (m10 - m01) / s; }
    else if (m00 > m11 && m00 > m22) { s = std::sqrt(1.0 + m00 - m11 - m22) * 2; w = (m21 - m12) / s; x = 0.25 * s; y = (m01 + m10) / s; z = (m02 + m20) / s; }
    else if (m11 > m22) { s = std::sqrt(1.0 + m11 - m00 - m22) * 2; w = (m02 - m20) / s; x = (m01 + m10) / s; y = 0.25 * s; z = (m12 + m21) / s; }
    else { s = std::sqrt(1.0 + m22 - m00 - m11) * 2; w = (m10 - m01) / s; x = (m02 + m20) / s; y = (m12 + m21) / s; z = 0.25 * s; }
    q[0] = (float)w; q[1] = (float)x; q[2] = (float)y; q[3] = (float)z;
}

// Distance (pixels) of a correspondence from the epipolar geometry of F (Sampson).
double sampson(const cv::Mat& F, const cv::Point2f& p, const cv::Point2f& q) {
    const double* f = F.ptr<double>();
    const double x1 = p.x, y1 = p.y, x2 = q.x, y2 = q.y;
    const double fx0 = f[0] * x1 + f[1] * y1 + f[2];
    const double fx1 = f[3] * x1 + f[4] * y1 + f[5];
    const double fx2 = f[6] * x1 + f[7] * y1 + f[8];
    const double ft0 = f[0] * x2 + f[3] * y2 + f[6];
    const double ft1 = f[1] * x2 + f[4] * y2 + f[7];
    const double num = x2 * fx0 + y2 * fx1 + fx2;
    const double den = fx0 * fx0 + fx1 * fx1 + ft0 * ft0 + ft1 * ft1;
    return den > 1e-12 ? std::sqrt(num * num / den) : 0.0;
}

struct Pair {
    int model = M_FAILED;
    int n = 0, inl = 0;
    float parallax = 0, err = 0;
    cv::Mat R = cv::Mat::eye(3, 3, CV_64F);
    cv::Vec3d t = cv::Vec3d(0, 0, 0);
    std::vector<char> in;  // per correspondence
};

// The camera between two frames: turned in place, looking at a flat scene, or moved through depth.
Pair solvePair(const cv::Mat& K, const std::vector<cv::Point2f>& a, const std::vector<cv::Point2f>& b) {
    Pair r;
    r.n = (int)a.size();
    r.in.assign(a.size(), 0);
    if (r.n < 20) return r;
    std::vector<float> d(a.size());
    for (size_t i = 0; i < a.size(); i++) d[i] = std::hypot(b[i].x - a[i].x, b[i].y - a[i].y);
    r.parallax = median(d);
    if (r.parallax < 0.25f) {  // the picture does not move: nothing to recover
        r.model = M_STILL;
        r.inl = r.n;
        r.err = r.parallax;
        std::fill(r.in.begin(), r.in.end(), 1);
        return r;
    }
    try {
        std::vector<uchar> mh, me;
        cv::Mat H = cv::findHomography(a, b, cv::RANSAC, 2.0, mh, 500, 0.995);
        const int inH = H.empty() ? 0 : cv::countNonZero(mh);
        cv::Mat E = cv::findEssentialMat(a, b, K, cv::RANSAC, 0.999, 1.0, me);
        const int inE = (E.empty() || E.rows != 3) ? 0 : cv::countNonZero(me);
        const bool flat = inH >= 15 && inH >= (int)(0.9 * inE);
        if (flat) {
            // H = K (R + t n^T / d) K^-1. Its inside part is a turn when the camera did not move.
            cv::Mat Hn = K.inv() * H * K;
            const double det = cv::determinant(Hn);
            if (std::abs(det) < 1e-9) return r;
            Hn /= std::cbrt(det);
            cv::SVD svd(Hn);
            cv::Mat R = svd.u * svd.vt;
            if (cv::determinant(R) < 0) R = -R;
            const double dev = cv::norm(Hn - R, cv::NORM_L2);
            r.R = R;
            r.model = dev < 0.05 ? M_ROTATION : M_PLANAR;
            r.inl = inH;
            for (size_t i = 0; i < a.size(); i++) r.in[i] = mh[i] ? 1 : 0;
            std::vector<float> e;
            for (size_t i = 0; i < a.size(); i++) if (mh[i]) {
                const double x = H.at<double>(0, 0) * a[i].x + H.at<double>(0, 1) * a[i].y + H.at<double>(0, 2);
                const double y = H.at<double>(1, 0) * a[i].x + H.at<double>(1, 1) * a[i].y + H.at<double>(1, 2);
                const double z = H.at<double>(2, 0) * a[i].x + H.at<double>(2, 1) * a[i].y + H.at<double>(2, 2);
                if (std::abs(z) > 1e-9) e.push_back((float)std::hypot(x / z - b[i].x, y / z - b[i].y));
            }
            r.err = median(e);
            return r;
        }
        if (inE < 15) return r;
        cv::Mat R, tt;
        std::vector<uchar> mc = me;
        const int good = cv::recoverPose(E, a, b, K, R, tt, mc);
        if (good < 15 || R.empty() || tt.empty()) return r;
        r.model = M_GENERAL;
        r.R = R;
        r.t = cv::Vec3d(tt.at<double>(0), tt.at<double>(1), tt.at<double>(2));
        r.inl = good;
        cv::Mat F = K.inv().t() * E * K.inv();
        std::vector<float> e;
        for (size_t i = 0; i < a.size(); i++) {
            r.in[i] = mc[i] ? 1 : 0;
            if (mc[i]) e.push_back((float)sampson(F, a[i], b[i]));
        }
        r.err = median(e);
    } catch (const cv::Exception&) {
        r.model = M_FAILED;
    }
    return r;
}

// Tries a few lenses on pairs with some movement and keeps the one the scene geometry agrees with most.
double autoFov(Ct* c, bool* found) {
    *found = false;
    const int nF = c->frame + 1;
    if (nF < 8) return 65.0;
    const int gap = std::max(2, std::min(8, nF / 10));
    const int step = std::max(1, nF / 12);
    std::vector<cv::Point2f> a, b;
    std::vector<int> ids;
    struct P { std::vector<cv::Point2f> a, b; };
    std::vector<P> use;
    for (int j = gap; j < nF && use.size() < 10; j += step) {
        corr(c, j - gap, j, a, b, ids);
        if (a.size() < 40) continue;
        std::vector<float> d(a.size());
        for (size_t i = 0; i < a.size(); i++) d[i] = std::hypot(b[i].x - a[i].x, b[i].y - a[i].y);
        if (median(d) < 2.0f) continue;
        use.push_back({a, b});
    }
    if (use.size() < 3) return 65.0;
    const double fovs[] = {40, 50, 60, 70, 80, 90};
    double score[6] = {0, 0, 0, 0, 0, 0};
    for (int k = 0; k < 6; k++) {
        const cv::Mat K = kMat(c, fovs[k]);
        for (const P& p : use) {
            try {
                std::vector<uchar> m;
                cv::Mat E = cv::findEssentialMat(p.a, p.b, K, cv::RANSAC, 0.999, 1.0, m);
                if (!E.empty() && E.rows == 3) score[k] += cv::countNonZero(m);
            } catch (const cv::Exception&) {}
        }
    }
    int best = 0;
    for (int k = 1; k < 6; k++) if (score[k] > score[best]) best = k;
    double second = 0;
    for (int k = 0; k < 6; k++) if (k != best) second = std::max(second, score[k]);
    if (score[best] < 1.03 * second) return 65.0;
    *found = true;
    return fovs[best];
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_graden_editor_CamTrackNative_create(JNIEnv*, jclass, jint w, jint h, jint maxPts) {
    Ct* c = new Ct();
    c->w = w; c->h = h; c->maxPts = std::max(60, (int)maxPts);
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT void JNICALL Java_com_graden_editor_CamTrackNative_release(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Ct*>(handle);
}

// Follows the points into the next frame (w x h bytes of brightness), replaces lost ones. stat: active, new, lost,
// sharpness, coverage, frame. Returns the frame's index, or a negative number on failure.
JNIEXPORT jint JNICALL Java_com_graden_editor_CamTrackNative_feed(JNIEnv* env, jclass, jlong handle, jobject buf, jfloatArray statArr) {
    Ct* c = reinterpret_cast<Ct*>(handle);
    if (!c) return -1;
    std::lock_guard<std::mutex> guard(c->mu);
    uint8_t* data = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(buf));
    if (!data) return -1;
    try {
        cv::Mat cur(c->h, c->w, CV_8UC1, data);
        cv::Mat lap;
        cv::Laplacian(cur, lap, CV_16S, 3);
        cv::Scalar mean, sd;
        cv::meanStdDev(lap, mean, sd);
        const float sharp = (float)(sd[0] * sd[0]);
        const int f = ++c->frame;
        int lost = 0, added = 0;
        if (f > 0 && !c->act.empty()) {
            std::vector<cv::Point2f> a, b, back;
            a.reserve(c->act.size());
            for (int id : c->act) a.push_back(c->tr[id].p.back());
            std::vector<uchar> s1, s2;
            std::vector<float> e1, e2;
            const cv::Size win(21, 21);
            const cv::TermCriteria tc(cv::TermCriteria::COUNT | cv::TermCriteria::EPS, 30, 0.01);
            cv::calcOpticalFlowPyrLK(c->prev, cur, a, b, s1, e1, win, 3, tc);
            cv::calcOpticalFlowPyrLK(cur, c->prev, b, back, s2, e2, win, 3, tc);
            std::vector<int> keep;
            std::vector<cv::Point2f> ka, kb;
            for (size_t i = 0; i < a.size(); i++) {
                const float dx = a[i].x - back[i].x, dy = a[i].y - back[i].y;
                const bool ok = s1[i] && s2[i] && dx * dx + dy * dy < 1.0f && b[i].x >= 3 && b[i].y >= 3 &&
                                b[i].x < c->w - 3 && b[i].y < c->h - 3;
                if (ok) { keep.push_back(c->act[i]); ka.push_back(a[i]); kb.push_back(b[i]); }
                else { c->tr[c->act[i]].alive = false; lost++; }
            }
            if (keep.size() >= 30) {
                std::vector<uchar> inl;
                cv::Mat F = cv::findFundamentalMat(ka, kb, cv::FM_RANSAC, 1.5, 0.99, inl);
                if (!F.empty() && inl.size() == keep.size())
                    for (size_t i = 0; i < keep.size(); i++) if (!inl[i]) c->tr[keep[i]].bad++;
            }
            c->act.clear();
            for (size_t i = 0; i < keep.size(); i++) {
                Track& t = c->tr[keep[i]];
                t.p.push_back(kb[i]);
                if (t.p.size() >= 4 && t.bad >= 3 && t.bad * 2 >= (int)t.p.size()) { t.alive = false; t.rejected = true; lost++; }
                else c->act.push_back(keep[i]);
            }
        }
        // New points, only where the picture lacks them.
        const int cellW = (c->w + c->cols - 1) / c->cols, cellH = (c->h + c->rows - 1) / c->rows;
        std::vector<int> cell(c->cols * c->rows, 0);
        for (int id : c->act) {
            const cv::Point2f& q = c->tr[id].p.back();
            const int cx = std::min(c->cols - 1, std::max(0, (int)(q.x / cellW)));
            const int cy = std::min(c->rows - 1, std::max(0, (int)(q.y / cellH)));
            cell[cy * c->cols + cx]++;
        }
        int empty = 0;
        for (int n : cell) if (n == 0) empty++;
        const int target = std::max(2, c->maxPts / (c->cols * c->rows));
        const bool need = f == 0 || (int)c->act.size() < c->maxPts * 3 / 4 || (f % 6 == 0 && empty > 0);
        if (need && (int)c->act.size() < c->maxPts && (int)c->tr.size() < MAX_TRACKS) {
            cv::Mat mask(c->h, c->w, CV_8UC1, cv::Scalar(255));
            const int md = std::max(8, c->w / 56);
            for (int id : c->act) cv::circle(mask, c->tr[id].p.back(), md, cv::Scalar(0), -1);
            std::vector<cv::Point2f> cand;
            cv::goodFeaturesToTrack(cur, cand, (c->maxPts - (int)c->act.size()) * 2, 0.006, md, mask, 5, false);
            if (!cand.empty())
                cv::cornerSubPix(cur, cand, cv::Size(4, 4), cv::Size(-1, -1),
                                 cv::TermCriteria(cv::TermCriteria::COUNT | cv::TermCriteria::EPS, 10, 0.05));
            for (const cv::Point2f& q : cand) {
                if ((int)c->act.size() >= c->maxPts) break;
                const int cx = std::min(c->cols - 1, std::max(0, (int)(q.x / cellW)));
                const int cy = std::min(c->rows - 1, std::max(0, (int)(q.y / cellH)));
                int& n = cell[cy * c->cols + cx];
                if (n >= target) continue;
                n++;
                Track t;
                t.first = f;
                t.p.push_back(q);
                c->tr.push_back(std::move(t));
                c->act.push_back((int)c->tr.size() - 1);
                added++;
            }
        }
        int occupied = 0;
        for (int n : cell) if (n > 0) occupied++;
        const float cov = (float)occupied / (float)cell.size();
        {
            std::lock_guard<std::mutex> sg(c->snapMu);
            c->snap.clear();
            for (int id : c->act) {
                const Track& t = c->tr[id];
                c->snap.push_back((float)id); c->snap.push_back(t.p.back().x); c->snap.push_back(t.p.back().y);
                c->snap.push_back((float)((int)t.p.size() == 1 ? ST_NEW : ST_TRACKED)); c->snap.push_back((float)((int)t.p.size() - 1));
            }
        }
        cur.copyTo(c->prev);
        c->sharp.push_back(sharp);
        c->cover.push_back(cov);
        if (statArr) {
            jfloat s[6] = {(jfloat)c->act.size(), (jfloat)added, (jfloat)lost, sharp, cov, (jfloat)f};
            env->SetFloatArrayRegion(statArr, 0, 6, s);
        }
        return f;
    } catch (const cv::Exception&) {
        return -2;
    }
}

// The points alive in a frame: id, x, y, state, age (5 floats each). Returns how many.
JNIEXPORT jint JNICALL Java_com_graden_editor_CamTrackNative_points(JNIEnv* env, jclass, jlong handle, jint frame, jfloatArray out, jint maxN) {
    Ct* c = reinterpret_cast<Ct*>(handle);
    if (!c || !out) return 0;
    std::lock_guard<std::mutex> guard(c->mu);
    std::vector<jfloat> v;
    int n = 0;
    for (size_t id = 0; id < c->tr.size() && n < maxN; id++) {
        const Track& t = c->tr[id];
        if (frame < t.first || frame >= t.first + (int)t.p.size()) continue;
        const cv::Point2f& q = t.p[frame - t.first];
        const int st = (t.rejected || t.rejSolve) ? ST_REJECTED : t.accepted ? ST_ACCEPTED : (frame == t.first ? ST_NEW : ST_TRACKED);
        v.push_back((jfloat)id); v.push_back(q.x); v.push_back(q.y); v.push_back((jfloat)st); v.push_back((jfloat)(frame - t.first));
        n++;
    }
    if (n > 0) env->SetFloatArrayRegion(out, 0, n * 5, v.data());
    return n;
}

// The points of the newest frame (same layout as points), safe to ask for while tracking goes on.
JNIEXPORT jint JNICALL Java_com_graden_editor_CamTrackNative_live(JNIEnv* env, jclass, jlong handle, jfloatArray out, jint maxN) {
    Ct* c = reinterpret_cast<Ct*>(handle);
    if (!c || !out) return 0;
    std::lock_guard<std::mutex> sg(c->snapMu);
    const int n = std::min((int)(c->snap.size() / 5), (int)maxN);
    if (n > 0) env->SetFloatArrayRegion(out, 0, n * 5, c->snap.data());
    return n;
}

// One point's history. stats: first frame, length, state, inlier votes, outlier votes, epipolar outlier frames.
// path: x, y per frame. Returns the length written to path.
JNIEXPORT jint JNICALL Java_com_graden_editor_CamTrackNative_trackInfo(JNIEnv* env, jclass, jlong handle, jint id, jfloatArray stats, jfloatArray path) {
    Ct* c = reinterpret_cast<Ct*>(handle);
    if (!c) return 0;
    std::lock_guard<std::mutex> guard(c->mu);
    if (id < 0 || id >= (jint)c->tr.size()) return 0;
    const Track& t = c->tr[id];
    const int st = (t.rejected || t.rejSolve) ? ST_REJECTED : t.accepted ? ST_ACCEPTED : ST_TRACKED;
    jfloat s[6] = {(jfloat)t.first, (jfloat)t.p.size(), (jfloat)st, (jfloat)t.in, (jfloat)t.out, (jfloat)t.bad};
    env->SetFloatArrayRegion(stats, 0, 6, s);
    const int cap = env->GetArrayLength(path) / 2;
    const int n = std::min((int)t.p.size(), cap);
    std::vector<jfloat> v(n * 2);
    for (int i = 0; i < n; i++) { v[i * 2] = t.p[i].x; v[i * 2 + 1] = t.p[i].y; }
    if (n > 0) env->SetFloatArrayRegion(path, 0, n * 2, v.data());
    return n;
}

// Takes a point out of the camera solve for good (the person called it unreliable).
JNIEXPORT void JNICALL Java_com_graden_editor_CamTrackNative_reject(JNIEnv*, jclass, jlong handle, jint id) {
    Ct* c = reinterpret_cast<Ct*>(handle);
    if (!c) return;
    std::lock_guard<std::mutex> guard(c->mu);
    if (id < 0 || id >= (jint)c->tr.size()) return;
    c->tr[id].rejected = true;
    c->tr[id].alive = false;
}

// Solves the camera between each neighbouring pair of frames. hfov: the lens's horizontal field of view in degrees,
// or 0 to pick one by trying several. out: RES floats per frame (see below); info: INFO floats. Returns the frame count.
// Per frame: qw qx qy qz (the camera's turn from the first frame), dx dy dz (the direction it moved since the last frame,
// in first-frame axes, unit; 0 when no move was found), model, inliers, matches, inlier ratio, error (px), parallax (px),
// sharpness.
JNIEXPORT jint JNICALL Java_com_graden_editor_CamTrackNative_solve(JNIEnv* env, jclass, jlong handle, jfloat hfov, jfloatArray out, jfloatArray info) {
    Ct* c = reinterpret_cast<Ct*>(handle);
    if (!c) return -1;
    std::lock_guard<std::mutex> guard(c->mu);
    const int nF = c->frame + 1;
    if (nF < 2 || env->GetArrayLength(out) < nF * RES || env->GetArrayLength(info) < INFO) return -1;
    for (Track& t : c->tr) { t.in = 0; t.out = 0; t.accepted = false; t.rejSolve = false; }
    bool found = false;
    double fov = hfov;
    if (fov <= 1.0) fov = autoFov(c, &found);
    const cv::Mat K = kMat(c, fov);
    std::vector<jfloat> res((size_t)nF * RES, 0.f);
    cv::Mat Rwc = cv::Mat::eye(3, 3, CV_64F);
    quat(Rwc, &res[0]);
    res[7] = M_REFERENCE;
    res[13] = c->sharp.empty() ? 0.f : c->sharp[0];
    int valid = 0, nGen = 0, nPla = 0, nRot = 0, nFail = 0, nStill = 0;
    std::vector<float> ratios, errs;
    std::vector<cv::Point2f> a, b;
    std::vector<int> ids;
    for (int i = 1; i < nF; i++) {
        corr(c, i - 1, i, a, b, ids);
        Pair p = solvePair(K, a, b);
        jfloat* o = &res[(size_t)i * RES];
        if (p.model == M_FAILED) {
            nFail++;
        } else {
            if (p.model != M_STILL) {
                for (size_t k = 0; k < ids.size(); k++) { if (p.in[k]) c->tr[ids[k]].in++; else c->tr[ids[k]].out++; }
                // Camera i = camera i-1 turned by R^T (the pair's R takes frame i-1 axes to frame i axes).
                Rwc = Rwc * p.R.t();
            }
            valid++;
            if (p.model == M_GENERAL) nGen++; else if (p.model == M_PLANAR) nPla++; else if (p.model == M_ROTATION) nRot++; else nStill++;
            ratios.push_back(p.n > 0 ? (float)p.inl / (float)p.n : 0.f);
            if (p.model != M_STILL) errs.push_back(p.err);
            if (p.model == M_GENERAL) {
                // Where the camera went, from frame i-1 to frame i, in first-frame axes (only its direction is known).
                cv::Mat prevR = Rwc * p.R;  // = Rwc of frame i-1
                cv::Mat dirCam = -(p.R.t() * cv::Mat(p.t));
                cv::Mat dw = prevR * dirCam;
                o[4] = (jfloat)dw.at<double>(0); o[5] = (jfloat)dw.at<double>(1); o[6] = (jfloat)dw.at<double>(2);
            }
        }
        quat(Rwc, o);
        o[7] = (jfloat)p.model;
        o[8] = (jfloat)p.inl;
        o[9] = (jfloat)p.n;
        o[10] = p.n > 0 ? (jfloat)p.inl / (jfloat)p.n : 0.f;
        o[11] = p.err;
        o[12] = p.parallax;
        o[13] = i < (int)c->sharp.size() ? c->sharp[i] : 0.f;
    }
    int rej = 0, acc = 0;
    for (Track& t : c->tr) {
        if (t.rejected) { rej++; continue; }
        if (t.in >= 2 && t.in > t.out) { t.accepted = true; acc++; }
        else if (t.in + t.out >= 3 && t.out > t.in) { t.rejSolve = true; rej++; }
    }
    float meanSharp = 0, meanCover = 0;
    for (float s : c->sharp) meanSharp += s;
    for (float s : c->cover) meanCover += s;
    if (!c->sharp.empty()) meanSharp /= c->sharp.size();
    if (!c->cover.empty()) meanCover /= c->cover.size();
    float meanRatio = 0;
    for (float r : ratios) meanRatio += r;
    if (!ratios.empty()) meanRatio /= ratios.size();
    jfloat inf[INFO] = {(jfloat)nF, (jfloat)valid, (jfloat)nGen, (jfloat)nPla, (jfloat)nRot, (jfloat)nFail, (jfloat)nStill,
                        meanRatio, median(errs), (jfloat)c->tr.size(), (jfloat)rej, (jfloat)acc, (jfloat)fov, found ? 1.f : 0.f,
                        meanSharp, meanCover};
    env->SetFloatArrayRegion(info, 0, INFO, inf);
    env->SetFloatArrayRegion(out, 0, nF * RES, res.data());
    return nF;
}

}  // extern "C"
