#include "probe_manager.h"

#include <android/log.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <limits>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <unordered_map>
#include <vector>

#include "class_redefiner.h"

namespace {

const char* kProbeTag = "jugg-jvmti-probe";
const char* kBridgeClassNameDotted =
    "com.sickworm.intellij.jugg.viewhierarchy.probe.JvmtiProbeBridge";

constexpr jint kAccStatic = 0x0008;
constexpr jint kAccBridge = 0x0040;
constexpr jint kAccNative = 0x0100;
constexpr jint kAccAbstract = 0x0400;
constexpr jint kAccSynthetic = 0x1000;

constexpr size_t kMaxUnfilteredCapturedVars = 32;
constexpr size_t kMaxFilteredCapturedVars = 64;

enum ClassLoaderTier {
  kTierExactApp = 0,
  kTierAppChild = 1,
  kTierAppAncestor = 2,
  kTierOther = 3,
};

struct BpLocationKey {
  jmethodID method;
  jlocation location;

  bool operator<(const BpLocationKey& other) const {
    const uintptr_t lhs = reinterpret_cast<uintptr_t>(method);
    const uintptr_t rhs = reinterpret_cast<uintptr_t>(other.method);
    if (lhs != rhs) {
      return lhs < rhs;
    }
    return location < other.location;
  }

  bool operator==(const BpLocationKey& other) const {
    return method == other.method && location == other.location;
  }
};

struct BpLocationState {
  int refcount = 0;
  bool physically_set = false;
};

struct ResolvedLocationMeta {
  jmethodID method;
  jlocation location;
  std::string class_name;
  std::string method_name;
  std::string method_desc;
  std::string source_file;
  jint line_number;
  bool is_static;

  std::string FormatDescriptor() const {
    std::string out = class_name + "#" + method_name + method_desc;
    if (line_number > 0) {
      if (!source_file.empty()) {
        out += " (" + source_file + ":" + std::to_string(line_number) + ")";
      } else {
        out += ":" + std::to_string(line_number);
      }
    }
    return out;
  }
};

struct ActiveProbe {
  std::string probe_id;
  int target_type = 0;  // 0 = method, 1 = line
  std::string target_class_sig;
  std::string target_method;
  std::string target_method_desc;
  std::string target_source_file;
  jint target_line = -1;
  std::vector<std::string> var_filter;
  int max_hits = 20;
  int hit_count = 0;
  bool pending = true;
  bool watch_class_prepare = true;
  bool completed = false;
  bool failed = false;
  std::string failure_reason;
  std::vector<ResolvedLocationMeta> locations;
};

struct TriggeredHit {
  std::string probe_id;
  ResolvedLocationMeta meta;
  std::vector<std::string> var_filter;
};

struct BoxedPrimitives {
  jclass boolean_cls = nullptr;
  jmethodID boolean_value_of = nullptr;
  jclass byte_cls = nullptr;
  jmethodID byte_value_of = nullptr;
  jclass char_cls = nullptr;
  jmethodID char_value_of = nullptr;
  jclass short_cls = nullptr;
  jmethodID short_value_of = nullptr;
  jclass int_cls = nullptr;
  jmethodID int_value_of = nullptr;
  jclass long_cls = nullptr;
  jmethodID long_value_of = nullptr;
  jclass float_cls = nullptr;
  jmethodID float_value_of = nullptr;
  jclass double_cls = nullptr;
  jmethodID double_value_of = nullptr;
  jclass string_cls = nullptr;
  jclass object_cls = nullptr;
};

// Strict lock hierarchy: ALWAYS acquire g_bp_op_mutex BEFORE g_probe_mutex.
// Never call JVMTI SetBreakpoint, ClearBreakpoint, or SetEventNotificationMode
// while holding g_probe_mutex, and never invoke Java callbacks while holding
// either mutex.
std::mutex g_bp_op_mutex;
std::mutex g_probe_mutex;

jvmtiEnv* g_probe_jvmti = nullptr;
bool g_probe_initialized = false;
jclass g_bridge_class = nullptr;
jobject g_app_class_loader = nullptr;
jmethodID g_get_parent_mid = nullptr;
jmethodID g_on_breakpoint_hit = nullptr;
jmethodID g_on_probe_activated = nullptr;
jmethodID g_on_probe_failed = nullptr;
BoxedPrimitives g_boxed;

// Protected by g_bp_op_mutex.
bool g_breakpoint_event_enabled = false;
bool g_class_prepare_event_enabled = false;

// Protected by g_probe_mutex.
std::unordered_map<std::string, ActiveProbe> g_probes;
std::map<BpLocationKey, BpLocationState> g_bp_states;
std::map<BpLocationKey, std::vector<std::string>> g_location_to_probes;

thread_local bool t_in_probe_callback = false;
thread_local int t_internal_suppression_depth = 0;

struct ReentrancyGuard {
  explicit ReentrancyGuard(bool* flag) : flag_(flag) { *flag_ = true; }
  ~ReentrancyGuard() { *flag_ = false; }
  bool* flag_;
};

std::string JStringToStd(JNIEnv* jni, jstring value) {
  if (value == nullptr) {
    return "";
  }
  const char* chars = jni->GetStringUTFChars(value, nullptr);
  if (chars == nullptr) {
    if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
    }
    return "";
  }
  std::string result(chars);
  jni->ReleaseStringUTFChars(value, chars);
  return result;
}

std::vector<std::string> JStringArrayToVector(JNIEnv* jni, jobjectArray arr) {
  std::vector<std::string> out;
  if (arr == nullptr) {
    return out;
  }
  const jsize len = jni->GetArrayLength(arr);
  out.reserve(static_cast<size_t>(len));
  for (jsize i = 0; i < len; ++i) {
    jstring elem = static_cast<jstring>(jni->GetObjectArrayElement(arr, i));
    if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
      continue;
    }
    if (elem != nullptr) {
      std::string s = JStringToStd(jni, elem);
      jni->DeleteLocalRef(elem);
      if (!s.empty()) {
        out.push_back(s);
      }
    }
  }
  return out;
}

jobjectArray BuildStringArray(JNIEnv* jni, const std::vector<std::string>& items) {
  jclass str_cls = g_boxed.string_cls != nullptr ? g_boxed.string_cls
                                                 : jni->FindClass("java/lang/String");
  if (str_cls == nullptr) {
    if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
    }
    return nullptr;
  }
  jobjectArray arr = jni->NewObjectArray(static_cast<jsize>(items.size()), str_cls, nullptr);
  if (arr == nullptr || jni->ExceptionCheck()) {
    jni->ExceptionClear();
    return nullptr;
  }
  for (size_t i = 0; i < items.size(); ++i) {
    jstring s = jni->NewStringUTF(items[i].c_str());
    if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
      continue;
    }
    jni->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
    jni->DeleteLocalRef(s);
    if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
    }
  }
  return arr;
}

jobjectArray BuildErrorResult(JNIEnv* jni, const std::string& message) {
  std::vector<std::string> items;
  items.push_back("ERROR");
  items.push_back(message);
  return BuildStringArray(jni, items);
}

std::string SignatureToDottedClassName(const std::string& sig) {
  std::string out = sig;
  if (out.size() >= 2 && out[0] == 'L' && out[out.size() - 1] == ';') {
    out = out.substr(1, out.size() - 2);
  }
  for (size_t i = 0; i < out.size(); ++i) {
    if (out[i] == '/') {
      out[i] = '.';
    }
  }
  return out;
}

std::string ExtractBaseName(const std::string& path) {
  const size_t slash = path.find_last_of("/\\");
  return slash == std::string::npos ? path : path.substr(slash + 1);
}

bool EndsWith(const std::string& str, const std::string& suffix) {
  return str.size() >= suffix.size() &&
         str.compare(str.size() - suffix.size(), suffix.size(), suffix) == 0;
}

std::string NormalizePackagePrefix(const std::string& raw) {
  if (raw.empty()) {
    return "";
  }
  std::string out = raw;
  for (size_t i = 0; i < out.size(); ++i) {
    if (out[i] == '.') {
      out[i] = '/';
    }
  }
  if (out[0] != 'L') {
    out = "L" + out;
  }
  if (out[out.size() - 1] != '/') {
    out += '/';
  }
  return out;
}

/**
 * Classifies `klass`'s defining ClassLoader relative to the Application ClassLoader hierarchy:
 * exact App ClassLoader > child of App ClassLoader > ancestor/bootstrap > unrelated loader.
 */
ClassLoaderTier ClassifyClassLoader(jvmtiEnv* jvmti, JNIEnv* jni, jclass klass) {
  jobject cls_loader = nullptr;
  if (jvmti->GetClassLoader(klass, &cls_loader) != JVMTI_ERROR_NONE) {
    return kTierOther;
  }
  if (cls_loader == nullptr) {
    // Bootstrap ClassLoader is always an ancestor of the Application ClassLoader.
    return kTierAppAncestor;
  }

  jobject app_loader = nullptr;
  jmethodID get_parent = nullptr;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    app_loader = g_app_class_loader;
    get_parent = g_get_parent_mid;
  }
  if (app_loader == nullptr) {
    jni->DeleteLocalRef(cls_loader);
    return kTierExactApp;
  }

  if (jni->IsSameObject(app_loader, cls_loader)) {
    jni->DeleteLocalRef(cls_loader);
    return kTierExactApp;
  }

  ClassLoaderTier tier = kTierOther;
  if (get_parent != nullptr && jni->PushLocalFrame(32) == 0) {
    // 1. Check whether cls_loader is a child/descendant of app_loader.
    jobject cursor = jni->CallObjectMethod(cls_loader, get_parent);
    if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
      cursor = nullptr;
    }
    int depth = 0;
    while (cursor != nullptr && depth < 12) {
      if (jni->IsSameObject(cursor, app_loader)) {
        tier = kTierAppChild;
        break;
      }
      jobject next = jni->CallObjectMethod(cursor, get_parent);
      if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
        next = nullptr;
      }
      jni->DeleteLocalRef(cursor);
      cursor = next;
      depth++;
    }

    // 2. Otherwise check whether cls_loader is an ancestor of app_loader.
    if (tier == kTierOther) {
      cursor = jni->CallObjectMethod(app_loader, get_parent);
      if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
        cursor = nullptr;
      }
      depth = 0;
      while (cursor != nullptr && depth < 12) {
        if (jni->IsSameObject(cursor, cls_loader)) {
          tier = kTierAppAncestor;
          break;
        }
        jobject next = jni->CallObjectMethod(cursor, get_parent);
        if (jni->ExceptionCheck()) {
          jni->ExceptionClear();
          next = nullptr;
        }
        jni->DeleteLocalRef(cursor);
        cursor = next;
        depth++;
      }
    }
    jni->PopLocalFrame(nullptr);
  }
  jni->DeleteLocalRef(cls_loader);
  return tier;
}

std::string GetSourceFileNameSafe(jvmtiEnv* jvmti, jclass klass) {
  char* sf = nullptr;
  if (jvmti->GetSourceFileName(klass, &sf) != JVMTI_ERROR_NONE || sf == nullptr) {
    return "";
  }
  std::string result(sf);
  jvmti->Deallocate(reinterpret_cast<unsigned char*>(sf));
  return result;
}

jint ResolveLineForLocation(jvmtiEnv* jvmti, jmethodID method, jlocation loc) {
  jint entry_count = 0;
  jvmtiLineNumberEntry* table = nullptr;
  if (jvmti->GetLineNumberTable(method, &entry_count, &table) != JVMTI_ERROR_NONE ||
      table == nullptr || entry_count <= 0) {
    if (table != nullptr) {
      jvmti->Deallocate(reinterpret_cast<unsigned char*>(table));
    }
    return -1;
  }
  jint best_line = table[0].line_number;
  jlocation best_loc = std::numeric_limits<jlocation>::min();
  for (jint i = 0; i < entry_count; ++i) {
    if (table[i].start_location <= loc && table[i].start_location >= best_loc) {
      best_loc = table[i].start_location;
      best_line = table[i].line_number;
    }
  }
  jvmti->Deallocate(reinterpret_cast<unsigned char*>(table));
  return best_line;
}

/**
 * Matches method target against a prepared class.
 * Returns false if the class is not yet prepared (JVMTI_ERROR_CLASS_NOT_PREPARED),
 * allowing OnClassPrepare to mount it once prepared.
 */
bool MatchMethodsOnClass(jvmtiEnv* jvmti, jclass klass,
                         const std::string& class_sig,
                         const std::string& method_name,
                         const std::string& method_desc,
                         std::vector<ResolvedLocationMeta>* out_locations,
                         bool* saw_uninstrumentable_only) {
  jint method_count = 0;
  jmethodID* methods = nullptr;
  const jvmtiError methods_err = jvmti->GetClassMethods(klass, &method_count, &methods);
  if (methods_err == JVMTI_ERROR_CLASS_NOT_PREPARED) {
    return false;
  }
  if (methods_err != JVMTI_ERROR_NONE || methods == nullptr) {
    return true;
  }

  const std::string dotted_class = SignatureToDottedClassName(class_sig);
  const std::string source_file = GetSourceFileNameSafe(jvmti, klass);
  const bool allow_synthetic_default = EndsWith(method_name, "$default");
  bool matched_any_name = false;
  bool added_any = false;

  for (jint i = 0; i < method_count; ++i) {
    jmethodID method = methods[i];
    char* name = nullptr;
    char* desc = nullptr;
    if (jvmti->GetMethodName(method, &name, &desc, nullptr) != JVMTI_ERROR_NONE) {
      if (name != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(name));
      if (desc != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(desc));
      continue;
    }
    const std::string m_name = name != nullptr ? name : "";
    const std::string m_desc = desc != nullptr ? desc : "";
    if (name != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(name));
    if (desc != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(desc));

    if (m_name != method_name) {
      continue;
    }
    if (!method_desc.empty() && m_desc != method_desc) {
      continue;
    }

    jint mods = 0;
    if (jvmti->GetMethodModifiers(method, &mods) != JVMTI_ERROR_NONE) {
      continue;
    }
    if (method_desc.empty() && !allow_synthetic_default &&
        ((mods & kAccSynthetic) != 0 || (mods & kAccBridge) != 0)) {
      continue;
    }

    matched_any_name = true;
    if ((mods & kAccAbstract) != 0 || (mods & kAccNative) != 0) {
      continue;
    }

    jlocation start_loc = 0;
    jlocation end_loc = 0;
    if (jvmti->GetMethodLocation(method, &start_loc, &end_loc) != JVMTI_ERROR_NONE) {
      continue;
    }

    ResolvedLocationMeta meta;
    meta.method = method;
    meta.location = start_loc;
    meta.class_name = dotted_class;
    meta.method_name = m_name;
    meta.method_desc = m_desc;
    meta.source_file = source_file;
    meta.line_number = ResolveLineForLocation(jvmti, method, start_loc);
    meta.is_static = (mods & kAccStatic) != 0;
    out_locations->push_back(meta);
    added_any = true;
  }

  jvmti->Deallocate(reinterpret_cast<unsigned char*>(methods));
  if (saw_uninstrumentable_only != nullptr) {
    *saw_uninstrumentable_only = matched_any_name && !added_any;
  }
  return true;
}

void MatchLineOnClass(jvmtiEnv* jvmti, jclass klass,
                      const std::string& class_sig,
                      const std::string& target_source_file,
                      const std::string& package_prefix_sig,
                      jint target_line,
                      std::vector<ResolvedLocationMeta>* out_locations) {
  if (!package_prefix_sig.empty() &&
      class_sig.compare(0, package_prefix_sig.size(), package_prefix_sig) != 0) {
    return;
  }
  const std::string sf = GetSourceFileNameSafe(jvmti, klass);
  if (sf.empty() || ExtractBaseName(sf) != target_source_file) {
    return;
  }

  jint method_count = 0;
  jmethodID* methods = nullptr;
  const jvmtiError methods_err = jvmti->GetClassMethods(klass, &method_count, &methods);
  if (methods_err != JVMTI_ERROR_NONE || methods == nullptr) {
    return;
  }

  const std::string dotted_class = SignatureToDottedClassName(class_sig);
  for (jint i = 0; i < method_count; ++i) {
    jmethodID method = methods[i];
    jint mods = 0;
    if (jvmti->GetMethodModifiers(method, &mods) != JVMTI_ERROR_NONE) {
      continue;
    }
    if ((mods & kAccAbstract) != 0 || (mods & kAccNative) != 0) {
      continue;
    }

    jint entry_count = 0;
    jvmtiLineNumberEntry* table = nullptr;
    if (jvmti->GetLineNumberTable(method, &entry_count, &table) != JVMTI_ERROR_NONE ||
        table == nullptr || entry_count <= 0) {
      if (table != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(table));
      }
      continue;
    }

    bool found = false;
    jlocation lowest_loc = std::numeric_limits<jlocation>::max();
    for (jint j = 0; j < entry_count; ++j) {
      if (table[j].line_number == target_line && table[j].start_location < lowest_loc) {
        lowest_loc = table[j].start_location;
        found = true;
      }
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(table));

    if (!found) {
      continue;
    }

    char* name = nullptr;
    char* desc = nullptr;
    if (jvmti->GetMethodName(method, &name, &desc, nullptr) != JVMTI_ERROR_NONE) {
      if (name != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(name));
      if (desc != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(desc));
      continue;
    }
    ResolvedLocationMeta meta;
    meta.method = method;
    meta.location = lowest_loc;
    meta.class_name = dotted_class;
    meta.method_name = name != nullptr ? name : "";
    meta.method_desc = desc != nullptr ? desc : "";
    meta.source_file = target_source_file;
    meta.line_number = target_line;
    meta.is_static = (mods & kAccStatic) != 0;
    if (name != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(name));
    if (desc != nullptr) jvmti->Deallocate(reinterpret_cast<unsigned char*>(desc));
    out_locations->push_back(meta);
  }

  jvmti->Deallocate(reinterpret_cast<unsigned char*>(methods));
}

bool WantsClassPrepareLocked() {
  for (std::unordered_map<std::string, ActiveProbe>::const_iterator it = g_probes.begin();
       it != g_probes.end(); ++it) {
    if (it->second.watch_class_prepare && !it->second.completed && !it->second.failed) {
      return true;
    }
  }
  return false;
}

bool WantsBreakpointEventLocked() {
  for (std::map<BpLocationKey, BpLocationState>::const_iterator it = g_bp_states.begin();
       it != g_bp_states.end(); ++it) {
    if (it->second.refcount > 0 && it->second.physically_set) {
      return true;
    }
  }
  return false;
}

/**
 * Reconciles physical JVMTI breakpoint clears and event notification modes
 * against logical state. Caller MUST hold `g_bp_op_mutex` and MUST NOT hold `g_probe_mutex`.
 * Only clears `physically_set` when ClearBreakpoint returns NONE or NOT_FOUND;
 * retains `physically_set = true` on any other JVMTI error so future reconciles retry.
 */
bool ReconcilePhysicalStateUnderOpLock(jvmtiEnv* jvmti, std::string* error_out) {
  std::vector<BpLocationKey> keys_to_clear;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    for (std::map<BpLocationKey, BpLocationState>::iterator it = g_bp_states.begin();
         it != g_bp_states.end(); ) {
      if (it->second.refcount <= 0) {
        if (it->second.physically_set) {
          keys_to_clear.push_back(it->first);
        } else {
          it = g_bp_states.erase(it);
          continue;
        }
      }
      ++it;
    }
  }

  bool all_ok = true;
  std::vector<BpLocationKey> cleared_keys;
  for (size_t i = 0; i < keys_to_clear.size(); ++i) {
    const jvmtiError err =
        jvmti->ClearBreakpoint(keys_to_clear[i].method, keys_to_clear[i].location);
    if (err == JVMTI_ERROR_NONE || err == JVMTI_ERROR_NOT_FOUND) {
      cleared_keys.push_back(keys_to_clear[i]);
    } else {
      all_ok = false;
      if (error_out != nullptr && error_out->empty()) {
        *error_out = "JVMTI ClearBreakpoint failed with error " + std::to_string(err);
      }
      __android_log_print(ANDROID_LOG_WARN, kProbeTag,
                          "ClearBreakpoint failed during reconcile: err=%d", err);
    }
  }

  bool want_bp = false;
  bool want_cp = false;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    for (size_t i = 0; i < cleared_keys.size(); ++i) {
      std::map<BpLocationKey, BpLocationState>::iterator it =
          g_bp_states.find(cleared_keys[i]);
      if (it != g_bp_states.end()) {
        it->second.physically_set = false;
        if (it->second.refcount <= 0) {
          g_bp_states.erase(it);
        }
      }
    }
    want_bp = WantsBreakpointEventLocked();
    want_cp = WantsClassPrepareLocked();
  }

  if (want_bp != g_breakpoint_event_enabled) {
    const jvmtiError err = jvmti->SetEventNotificationMode(
        want_bp ? JVMTI_ENABLE : JVMTI_DISABLE, JVMTI_EVENT_BREAKPOINT, nullptr);
    if (err == JVMTI_ERROR_NONE) {
      g_breakpoint_event_enabled = want_bp;
    } else {
      all_ok = false;
      if (error_out != nullptr && error_out->empty()) {
        *error_out = "SetEventNotificationMode(BREAKPOINT) failed with error " +
                     std::to_string(err);
      }
      __android_log_print(ANDROID_LOG_WARN, kProbeTag,
                          "SetEventNotificationMode(BREAKPOINT=%d) failed: %d",
                          want_bp ? 1 : 0, err);
    }
  }
  if (want_cp != g_class_prepare_event_enabled) {
    const jvmtiError err = jvmti->SetEventNotificationMode(
        want_cp ? JVMTI_ENABLE : JVMTI_DISABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr);
    if (err == JVMTI_ERROR_NONE) {
      g_class_prepare_event_enabled = want_cp;
    } else {
      all_ok = false;
      if (error_out != nullptr && error_out->empty()) {
        *error_out = "SetEventNotificationMode(CLASS_PREPARE) failed with error " +
                     std::to_string(err);
      }
      __android_log_print(ANDROID_LOG_WARN, kProbeTag,
                          "SetEventNotificationMode(CLASS_PREPARE=%d) failed: %d",
                          want_cp ? 1 : 0, err);
    }
  }
  return all_ok;
}

void RollbackNewlySetBreakpointsUnderOpLock(
    jvmtiEnv* jvmti, const std::vector<BpLocationKey>& newly_set_physically) {
  std::vector<BpLocationKey> failed_to_clear;
  for (size_t i = 0; i < newly_set_physically.size(); ++i) {
    const jvmtiError err = jvmti->ClearBreakpoint(
        newly_set_physically[i].method, newly_set_physically[i].location);
    if (err != JVMTI_ERROR_NONE && err != JVMTI_ERROR_NOT_FOUND) {
      failed_to_clear.push_back(newly_set_physically[i]);
      __android_log_print(ANDROID_LOG_WARN, kProbeTag,
                          "Rollback ClearBreakpoint failed: err=%d", err);
    }
  }
  if (!failed_to_clear.empty()) {
    // Keep physically_set = true in tracking map so subsequent reconciles retry clearing it.
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    for (size_t i = 0; i < failed_to_clear.size(); ++i) {
      BpLocationState& st = g_bp_states[failed_to_clear[i]];
      st.physically_set = true;
    }
  }
}

void DetachProbeLocationsLocked(const ActiveProbe& probe) {
  for (size_t i = 0; i < probe.locations.size(); ++i) {
    const BpLocationKey key = {probe.locations[i].method, probe.locations[i].location};
    std::map<BpLocationKey, std::vector<std::string>>::iterator loc_it =
        g_location_to_probes.find(key);
    if (loc_it != g_location_to_probes.end()) {
      std::vector<std::string>& ids = loc_it->second;
      ids.erase(std::remove(ids.begin(), ids.end(), probe.probe_id), ids.end());
      if (ids.empty()) {
        g_location_to_probes.erase(loc_it);
      }
    }
    std::map<BpLocationKey, BpLocationState>::iterator st_it = g_bp_states.find(key);
    if (st_it != g_bp_states.end()) {
      st_it->second.refcount -= 1;
      if (st_it->second.refcount < 0) {
        st_it->second.refcount = 0;
      }
    }
  }
}

/**
 * Shared idempotent deduplicating mount path used by both initial scan and OnClassPrepare.
 * Caller MUST hold `g_bp_op_mutex` and MUST NOT hold `g_probe_mutex`.
 * Commits active state and refcounts ONLY after physical SetBreakpoint and
 * JVMTI_EVENT_BREAKPOINT enablement succeed.
 */
bool MountLocationsUnderOpLock(
    jvmtiEnv* jvmti, const std::string& probe_id,
    const std::vector<ResolvedLocationMeta>& candidates,
    bool disable_class_prepare_on_success,
    std::vector<std::string>* out_newly_mounted_descs,
    std::string* out_error) {
  std::vector<ResolvedLocationMeta> new_locations;
  std::vector<BpLocationKey> keys_to_physically_set;

  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    std::unordered_map<std::string, ActiveProbe>::iterator it = g_probes.find(probe_id);
    if (it == g_probes.end() || it->second.completed || it->second.failed) {
      return true;
    }
    const ActiveProbe& probe = it->second;

    std::set<BpLocationKey> existing_keys;
    for (size_t i = 0; i < probe.locations.size(); ++i) {
      existing_keys.insert({probe.locations[i].method, probe.locations[i].location});
    }

    std::set<BpLocationKey> queued_physical;
    for (size_t i = 0; i < candidates.size(); ++i) {
      const BpLocationKey key = {candidates[i].method, candidates[i].location};
      if (existing_keys.find(key) != existing_keys.end()) {
        continue;
      }
      existing_keys.insert(key);
      new_locations.push_back(candidates[i]);

      std::map<BpLocationKey, BpLocationState>::const_iterator st_it = g_bp_states.find(key);
      const bool already_set = (st_it != g_bp_states.end() && st_it->second.physically_set);
      if (!already_set && queued_physical.find(key) == queued_physical.end()) {
        queued_physical.insert(key);
        keys_to_physically_set.push_back(key);
      }
    }
  }

  if (new_locations.empty()) {
    return true;
  }

  std::vector<BpLocationKey> newly_set_physically;
  jvmtiError set_err = JVMTI_ERROR_NONE;
  for (size_t i = 0; i < keys_to_physically_set.size(); ++i) {
    const jvmtiError err =
        jvmti->SetBreakpoint(keys_to_physically_set[i].method,
                             keys_to_physically_set[i].location);
    if (err != JVMTI_ERROR_NONE && err != JVMTI_ERROR_DUPLICATE) {
      set_err = err;
      break;
    }
    if (err == JVMTI_ERROR_NONE) {
      newly_set_physically.push_back(keys_to_physically_set[i]);
    }
  }

  if (set_err != JVMTI_ERROR_NONE) {
    RollbackNewlySetBreakpointsUnderOpLock(jvmti, newly_set_physically);
    if (out_error != nullptr) {
      *out_error = "JVMTI SetBreakpoint failed with error " + std::to_string(set_err);
    }
    return false;
  }

  if (!g_breakpoint_event_enabled) {
    const jvmtiError mode_err = jvmti->SetEventNotificationMode(
        JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, nullptr);
    if (mode_err != JVMTI_ERROR_NONE) {
      RollbackNewlySetBreakpointsUnderOpLock(jvmti, newly_set_physically);
      if (out_error != nullptr) {
        *out_error = "JVMTI SetEventNotificationMode(BREAKPOINT) failed with error " +
                     std::to_string(mode_err);
      }
      return false;
    }
    g_breakpoint_event_enabled = true;
  }

  bool committed = false;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    std::unordered_map<std::string, ActiveProbe>::iterator it = g_probes.find(probe_id);
    if (it != g_probes.end() && !it->second.completed && !it->second.failed) {
      ActiveProbe& probe = it->second;
      probe.pending = false;
      if (disable_class_prepare_on_success) {
        probe.watch_class_prepare = false;
      }
      for (size_t i = 0; i < new_locations.size(); ++i) {
        const BpLocationKey key = {new_locations[i].method, new_locations[i].location};
        probe.locations.push_back(new_locations[i]);
        g_location_to_probes[key].push_back(probe.probe_id);
        BpLocationState& st = g_bp_states[key];
        st.refcount += 1;
        st.physically_set = true;
        if (out_newly_mounted_descs != nullptr) {
          out_newly_mounted_descs->push_back(new_locations[i].FormatDescriptor());
        }
      }
      committed = true;
    }
  }

  if (!committed) {
    RollbackNewlySetBreakpointsUnderOpLock(jvmti, newly_set_physically);
  }

  ReconcilePhysicalStateUnderOpLock(jvmti, nullptr);
  return true;
}

bool InitBoxedPrimitives(JNIEnv* jni) {
  auto load_global = [&](const char* name) -> jclass {
    jclass local = jni->FindClass(name);
    if (local == nullptr || jni->ExceptionCheck()) {
      jni->ExceptionClear();
      return nullptr;
    }
    jclass global = static_cast<jclass>(jni->NewGlobalRef(local));
    jni->DeleteLocalRef(local);
    return global;
  };

  g_boxed.boolean_cls = load_global("java/lang/Boolean");
  g_boxed.byte_cls = load_global("java/lang/Byte");
  g_boxed.char_cls = load_global("java/lang/Character");
  g_boxed.short_cls = load_global("java/lang/Short");
  g_boxed.int_cls = load_global("java/lang/Integer");
  g_boxed.long_cls = load_global("java/lang/Long");
  g_boxed.float_cls = load_global("java/lang/Float");
  g_boxed.double_cls = load_global("java/lang/Double");
  g_boxed.string_cls = load_global("java/lang/String");
  g_boxed.object_cls = load_global("java/lang/Object");

  if (!g_boxed.boolean_cls || !g_boxed.byte_cls || !g_boxed.char_cls ||
      !g_boxed.short_cls || !g_boxed.int_cls || !g_boxed.long_cls ||
      !g_boxed.float_cls || !g_boxed.double_cls || !g_boxed.string_cls ||
      !g_boxed.object_cls) {
    return false;
  }

  g_boxed.boolean_value_of =
      jni->GetStaticMethodID(g_boxed.boolean_cls, "valueOf", "(Z)Ljava/lang/Boolean;");
  g_boxed.byte_value_of =
      jni->GetStaticMethodID(g_boxed.byte_cls, "valueOf", "(B)Ljava/lang/Byte;");
  g_boxed.char_value_of =
      jni->GetStaticMethodID(g_boxed.char_cls, "valueOf", "(C)Ljava/lang/Character;");
  g_boxed.short_value_of =
      jni->GetStaticMethodID(g_boxed.short_cls, "valueOf", "(S)Ljava/lang/Short;");
  g_boxed.int_value_of =
      jni->GetStaticMethodID(g_boxed.int_cls, "valueOf", "(I)Ljava/lang/Integer;");
  g_boxed.long_value_of =
      jni->GetStaticMethodID(g_boxed.long_cls, "valueOf", "(J)Ljava/lang/Long;");
  g_boxed.float_value_of =
      jni->GetStaticMethodID(g_boxed.float_cls, "valueOf", "(F)Ljava/lang/Float;");
  g_boxed.double_value_of =
      jni->GetStaticMethodID(g_boxed.double_cls, "valueOf", "(D)Ljava/lang/Double;");

  if (jni->ExceptionCheck()) {
    jni->ExceptionClear();
    return false;
  }
  return g_boxed.boolean_value_of && g_boxed.byte_value_of &&
         g_boxed.char_value_of && g_boxed.short_value_of &&
         g_boxed.int_value_of && g_boxed.long_value_of &&
         g_boxed.float_value_of && g_boxed.double_value_of;
}

bool ReadLocalVariableValue(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                            const jvmtiLocalVariableEntry& entry,
                            jobject* out_value) {
  *out_value = nullptr;
  if (entry.signature == nullptr || entry.signature[0] == '\0') {
    return false;
  }
  const char type = entry.signature[0];
  jvmtiError err = JVMTI_ERROR_NONE;
  switch (type) {
    case 'Z': {
      jint v = 0;
      err = jvmti->GetLocalInt(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.boolean_cls, g_boxed.boolean_value_of, v != 0 ? JNI_TRUE : JNI_FALSE);
      break;
    }
    case 'B': {
      jint v = 0;
      err = jvmti->GetLocalInt(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.byte_cls, g_boxed.byte_value_of, static_cast<jbyte>(v));
      break;
    }
    case 'C': {
      jint v = 0;
      err = jvmti->GetLocalInt(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.char_cls, g_boxed.char_value_of, static_cast<jchar>(v));
      break;
    }
    case 'S': {
      jint v = 0;
      err = jvmti->GetLocalInt(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.short_cls, g_boxed.short_value_of, static_cast<jshort>(v));
      break;
    }
    case 'I': {
      jint v = 0;
      err = jvmti->GetLocalInt(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.int_cls, g_boxed.int_value_of, v);
      break;
    }
    case 'J': {
      jlong v = 0;
      err = jvmti->GetLocalLong(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.long_cls, g_boxed.long_value_of, v);
      break;
    }
    case 'F': {
      jfloat v = 0.0f;
      err = jvmti->GetLocalFloat(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.float_cls, g_boxed.float_value_of, v);
      break;
    }
    case 'D': {
      jdouble v = 0.0;
      err = jvmti->GetLocalDouble(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = jni->CallStaticObjectMethod(
          g_boxed.double_cls, g_boxed.double_value_of, v);
      break;
    }
    case 'L':
    case '[': {
      jobject v = nullptr;
      err = jvmti->GetLocalObject(thread, 0, entry.slot, &v);
      if (err != JVMTI_ERROR_NONE) return false;
      *out_value = v;
      return true;
    }
    default:
      return false;
  }
  if (jni->ExceptionCheck()) {
    jni->ExceptionClear();
    return false;
  }
  return true;
}

void NotifyProbeActivated(JNIEnv* jni, const std::string& probe_id,
                          const std::vector<std::string>& locations) {
  jclass bridge_cls = nullptr;
  jmethodID mid = nullptr;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    bridge_cls = g_bridge_class;
    mid = g_on_probe_activated;
  }
  if (bridge_cls == nullptr || mid == nullptr) {
    return;
  }
  if (jni->PushLocalFrame(16) < 0) {
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    return;
  }
  jstring j_probe_id = jni->NewStringUTF(probe_id.c_str());
  jobjectArray j_locs = BuildStringArray(jni, locations);
  if (!jni->ExceptionCheck()) {
    jni->CallStaticVoidMethod(bridge_cls, mid, j_probe_id, j_locs);
  }
  if (jni->ExceptionCheck()) {
    jni->ExceptionDescribe();
    jni->ExceptionClear();
  }
  jni->PopLocalFrame(nullptr);
}

void NotifyProbeFailed(JNIEnv* jni, const std::string& probe_id,
                       const std::string& error_message) {
  jclass bridge_cls = nullptr;
  jmethodID mid = nullptr;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    bridge_cls = g_bridge_class;
    mid = g_on_probe_failed;
  }
  if (bridge_cls == nullptr || mid == nullptr) {
    return;
  }
  if (jni->PushLocalFrame(16) < 0) {
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    return;
  }
  jstring j_probe_id = jni->NewStringUTF(probe_id.c_str());
  jstring j_err = jni->NewStringUTF(error_message.c_str());
  if (!jni->ExceptionCheck()) {
    jni->CallStaticVoidMethod(bridge_cls, mid, j_probe_id, j_err);
  }
  if (jni->ExceptionCheck()) {
    jni->ExceptionDescribe();
    jni->ExceptionClear();
  }
  jni->PopLocalFrame(nullptr);
}

void JNICALL OnBreakpoint(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread,
                          jmethodID method, jlocation location) {
  if (t_in_probe_callback || t_internal_suppression_depth > 0) {
    return;
  }
  ReentrancyGuard guard(&t_in_probe_callback);

  std::vector<TriggeredHit> triggered;
  bool needs_reconcile = false;
  jclass bridge_cls = nullptr;
  jmethodID on_hit_mid = nullptr;

  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    bridge_cls = g_bridge_class;
    on_hit_mid = g_on_breakpoint_hit;
    const BpLocationKey key = {method, location};
    std::map<BpLocationKey, std::vector<std::string>>::iterator loc_it =
        g_location_to_probes.find(key);
    if (loc_it == g_location_to_probes.end() || loc_it->second.empty()) {
      return;
    }

    const std::vector<std::string> candidate_ids = loc_it->second;
    for (size_t i = 0; i < candidate_ids.size(); ++i) {
      std::unordered_map<std::string, ActiveProbe>::iterator p_it =
          g_probes.find(candidate_ids[i]);
      if (p_it == g_probes.end()) {
        continue;
      }
      ActiveProbe& probe = p_it->second;
      if (probe.completed || probe.failed || probe.hit_count >= probe.max_hits) {
        continue;
      }
      probe.hit_count += 1;

      TriggeredHit hit;
      hit.probe_id = probe.probe_id;
      hit.var_filter = probe.var_filter;
      for (size_t loc_idx = 0; loc_idx < probe.locations.size(); ++loc_idx) {
        if (probe.locations[loc_idx].method == method &&
            probe.locations[loc_idx].location == location) {
          hit.meta = probe.locations[loc_idx];
          break;
        }
      }
      triggered.push_back(hit);

      if (probe.hit_count >= probe.max_hits) {
        probe.completed = true;
        probe.watch_class_prepare = false;
        DetachProbeLocationsLocked(probe);
        g_probes.erase(p_it);
        needs_reconcile = true;
      }
    }
  }

  if (needs_reconcile) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    ReconcilePhysicalStateUnderOpLock(jvmti, nullptr);
  }

  if (triggered.empty() || bridge_cls == nullptr || on_hit_mid == nullptr) {
    return;
  }

  jint var_count = 0;
  jvmtiLocalVariableEntry* var_table = nullptr;
  const jvmtiError lvt_err =
      jvmti->GetLocalVariableTable(method, &var_count, &var_table);
  const bool has_lvt = (lvt_err == JVMTI_ERROR_NONE && var_table != nullptr && var_count > 0);

  for (size_t hit_idx = 0; hit_idx < triggered.size(); ++hit_idx) {
    const TriggeredHit& hit = triggered[hit_idx];
    const size_t max_vars =
        hit.var_filter.empty() ? kMaxUnfilteredCapturedVars : kMaxFilteredCapturedVars;
    if (jni->PushLocalFrame(static_cast<jint>(max_vars * 2 + 32)) < 0) {
      if (jni->ExceptionCheck()) {
        jni->ExceptionClear();
      }
      continue;
    }

    jobject self_obj = nullptr;
    if (!hit.meta.is_static) {
      if (jvmti->GetLocalInstance(thread, 0, &self_obj) != JVMTI_ERROR_NONE) {
        self_obj = nullptr;
      }
    }

    std::vector<std::string> captured_names;
    std::vector<jobject> captured_values;
    std::set<std::string> seen_names;
    jint dropped_local_count = 0;
    const bool has_filter = !hit.var_filter.empty();

    if (has_lvt) {
      for (jint i = 0; i < var_count; ++i) {
        const jvmtiLocalVariableEntry& entry = var_table[i];
        // ART LVT live range is half-open [start_location, start_location + length).
        if (entry.name == nullptr || entry.name[0] == '\0' || entry.length <= 0) {
          continue;
        }
        if (location < entry.start_location ||
            location >= entry.start_location + static_cast<jlocation>(entry.length)) {
          continue;
        }
        const std::string var_name(entry.name);
        if (var_name == "this") {
          continue;
        }
        if (has_filter &&
            std::find(hit.var_filter.begin(), hit.var_filter.end(), var_name) ==
                hit.var_filter.end()) {
          continue;
        }
        if (seen_names.find(var_name) != seen_names.end()) {
          continue;
        }

        if (captured_names.size() >= max_vars) {
          seen_names.insert(var_name);
          dropped_local_count += 1;
          continue;
        }

        jobject boxed_val = nullptr;
        if (ReadLocalVariableValue(jvmti, jni, thread, entry, &boxed_val)) {
          seen_names.insert(var_name);
          captured_names.push_back(var_name);
          captured_values.push_back(boxed_val);
        }
      }
    }

    jobjectArray j_var_names = BuildStringArray(jni, captured_names);
    jobjectArray j_var_values = jni->NewObjectArray(
        static_cast<jsize>(captured_values.size()), g_boxed.object_cls, nullptr);
    if (j_var_values != nullptr && !jni->ExceptionCheck()) {
      for (size_t i = 0; i < captured_values.size(); ++i) {
        jni->SetObjectArrayElement(j_var_values, static_cast<jsize>(i), captured_values[i]);
        if (jni->ExceptionCheck()) {
          jni->ExceptionClear();
        }
      }
    } else if (jni->ExceptionCheck()) {
      jni->ExceptionClear();
    }

    jstring j_probe_id = jni->NewStringUTF(hit.probe_id.c_str());
    jstring j_class_name = jni->NewStringUTF(hit.meta.class_name.c_str());
    jstring j_method_name = jni->NewStringUTF(hit.meta.method_name.c_str());
    jstring j_method_desc = jni->NewStringUTF(hit.meta.method_desc.c_str());
    jstring j_source_file = jni->NewStringUTF(hit.meta.source_file.c_str());

    if (!jni->ExceptionCheck()) {
      jni->CallStaticVoidMethod(bridge_cls, on_hit_mid, j_probe_id, j_class_name,
                                j_method_name, j_method_desc, j_source_file,
                                hit.meta.line_number, self_obj, j_var_names,
                                j_var_values, dropped_local_count);
    }
    if (jni->ExceptionCheck()) {
      jni->ExceptionDescribe();
      jni->ExceptionClear();
    }

    jni->PopLocalFrame(nullptr);
  }

  if (var_table != nullptr) {
    for (jint i = 0; i < var_count; ++i) {
      if (var_table[i].name != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(var_table[i].name));
      }
      if (var_table[i].signature != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(var_table[i].signature));
      }
      if (var_table[i].generic_signature != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(var_table[i].generic_signature));
      }
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(var_table));
  }
}

void JNICALL OnClassPrepare(jvmtiEnv* jvmti, JNIEnv* jni, jthread thread, jclass klass) {
  char* sig_raw = nullptr;
  if (jvmti->GetClassSignature(klass, &sig_raw, nullptr) != JVMTI_ERROR_NONE ||
      sig_raw == nullptr) {
    return;
  }
  const std::string class_sig(sig_raw);
  jvmti->Deallocate(reinterpret_cast<unsigned char*>(sig_raw));

  std::vector<ActiveProbe> candidates;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    for (std::unordered_map<std::string, ActiveProbe>::const_iterator it = g_probes.begin();
         it != g_probes.end(); ++it) {
      const ActiveProbe& p = it->second;
      if (!p.watch_class_prepare || p.completed || p.failed) {
        continue;
      }
      if (p.target_type == 0) {
        if (p.pending && p.target_class_sig == class_sig) {
          candidates.push_back(p);
        }
      } else {
        if (p.target_class_sig.empty() ||
            class_sig.compare(0, p.target_class_sig.size(), p.target_class_sig) == 0) {
          candidates.push_back(p);
        }
      }
    }
  }

  if (candidates.empty()) {
    return;
  }

  struct DeferredMount {
    std::string probe_id;
    int target_type;
    std::vector<ResolvedLocationMeta> locations;
    bool terminal_error = false;
    std::string error_message;
  };
  std::vector<DeferredMount> mounts;

  for (size_t i = 0; i < candidates.size(); ++i) {
    const ActiveProbe& p = candidates[i];
    if (p.target_type == 0) {
      // Enforce the exact same Application ClassLoader hierarchy filter as initial scan:
      // ignore unrelated ClassLoaders (kTierOther) whenever Application ClassLoader is known.
      bool has_app_loader = false;
      {
        std::lock_guard<std::mutex> lock(g_probe_mutex);
        has_app_loader = (g_app_class_loader != nullptr);
      }
      if (has_app_loader && ClassifyClassLoader(jvmti, jni, klass) == kTierOther) {
        continue;
      }
      DeferredMount dm;
      dm.probe_id = p.probe_id;
      dm.target_type = 0;
      bool saw_uninstrumentable_only = false;
      MatchMethodsOnClass(jvmti, klass, class_sig, p.target_method,
                          p.target_method_desc, &dm.locations,
                          &saw_uninstrumentable_only);
      if (dm.locations.empty()) {
        dm.terminal_error = true;
        if (saw_uninstrumentable_only) {
          dm.error_message = "Cannot set breakpoint on abstract or native method '" +
                             p.target_method + "' in " +
                             SignatureToDottedClassName(class_sig);
        } else {
          dm.error_message = "Method '" + p.target_method + p.target_method_desc +
                             "' not found in prepared class " +
                             SignatureToDottedClassName(class_sig);
        }
      }
      mounts.push_back(dm);
    } else {
      DeferredMount dm;
      dm.probe_id = p.probe_id;
      dm.target_type = 1;
      MatchLineOnClass(jvmti, klass, class_sig, p.target_source_file,
                       p.target_class_sig, p.target_line, &dm.locations);
      if (!dm.locations.empty()) {
        mounts.push_back(dm);
      }
    }
  }

  if (mounts.empty()) {
    return;
  }

  std::vector<std::pair<std::string, std::vector<std::string>>> activated_notifications;
  std::vector<std::pair<std::string, std::string>> failed_notifications;

  {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    for (size_t i = 0; i < mounts.size(); ++i) {
      const DeferredMount& dm = mounts[i];
      if (dm.terminal_error) {
        bool marked_failed = false;
        {
          std::lock_guard<std::mutex> lock(g_probe_mutex);
          std::unordered_map<std::string, ActiveProbe>::iterator it =
              g_probes.find(dm.probe_id);
          if (it != g_probes.end() && it->second.pending &&
              !it->second.completed && !it->second.failed) {
            DetachProbeLocationsLocked(it->second);
            it->second.locations.clear();
            it->second.failed = true;
            it->second.watch_class_prepare = false;
            it->second.failure_reason = dm.error_message;
            marked_failed = true;
          }
        }
        if (marked_failed) {
          ReconcilePhysicalStateUnderOpLock(jvmti, nullptr);
          failed_notifications.push_back(std::make_pair(dm.probe_id, dm.error_message));
        }
        continue;
      }

      std::vector<std::string> newly_mounted;
      std::string mount_err;
      const bool disable_cp_on_success = (dm.target_type == 0);
      if (!MountLocationsUnderOpLock(jvmti, dm.probe_id, dm.locations,
                                     disable_cp_on_success, &newly_mounted, &mount_err)) {
        // Whether pending or already active (live line probe adding another class/lambda),
        // roll back ALL locations owned by this probe and transition to terminal failed state.
        bool transition_failed = false;
        {
          std::lock_guard<std::mutex> lock(g_probe_mutex);
          std::unordered_map<std::string, ActiveProbe>::iterator it =
              g_probes.find(dm.probe_id);
          if (it != g_probes.end() && !it->second.completed && !it->second.failed) {
            DetachProbeLocationsLocked(it->second);
            it->second.locations.clear();
            it->second.failed = true;
            it->second.watch_class_prepare = false;
            it->second.failure_reason = mount_err;
            transition_failed = true;
          }
        }
        ReconcilePhysicalStateUnderOpLock(jvmti, nullptr);
        if (transition_failed) {
          failed_notifications.push_back(std::make_pair(dm.probe_id, mount_err));
        }
        continue;
      }

      if (!newly_mounted.empty()) {
        activated_notifications.push_back(std::make_pair(dm.probe_id, newly_mounted));
      }
    }
  }

  for (size_t i = 0; i < activated_notifications.size(); ++i) {
    NotifyProbeActivated(jni, activated_notifications[i].first,
                         activated_notifications[i].second);
  }
  for (size_t i = 0; i < failed_notifications.size(); ++i) {
    NotifyProbeFailed(jni, failed_notifications[i].first,
                      failed_notifications[i].second);
  }
}

void AbortPendingProbeUnderOpLock(jvmtiEnv* jvmti, const std::string& probe_id) {
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    std::unordered_map<std::string, ActiveProbe>::iterator it = g_probes.find(probe_id);
    if (it != g_probes.end()) {
      DetachProbeLocationsLocked(it->second);
      g_probes.erase(it);
    }
  }
  ReconcilePhysicalStateUnderOpLock(jvmti, nullptr);
}

jobjectArray FinalizeInstallResult(jvmtiEnv* jvmti, JNIEnv* jni,
                                   const std::string& probe_id) {
  std::vector<std::string> active_descriptors;
  bool is_failed = false;
  std::string fail_reason;

  {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    bool erase_failed = false;
    {
      std::lock_guard<std::mutex> lock(g_probe_mutex);
      std::unordered_map<std::string, ActiveProbe>::iterator it = g_probes.find(probe_id);
      if (it == g_probes.end()) {
        active_descriptors.push_back("ACTIVE");
      } else if (it->second.failed) {
        is_failed = true;
        fail_reason = it->second.failure_reason;
        DetachProbeLocationsLocked(it->second);
        g_probes.erase(it);
        erase_failed = true;
      } else if (!it->second.locations.empty()) {
        active_descriptors.push_back("ACTIVE");
        for (size_t i = 0; i < it->second.locations.size(); ++i) {
          active_descriptors.push_back(it->second.locations[i].FormatDescriptor());
        }
      }
    }
    if (erase_failed) {
      ReconcilePhysicalStateUnderOpLock(jvmti, nullptr);
    }
  }

  if (is_failed) {
    return BuildErrorResult(jni, fail_reason.empty() ? "Breakpoint probe failed" : fail_reason);
  }
  if (!active_descriptors.empty()) {
    return BuildStringArray(jni, active_descriptors);
  }
  std::vector<std::string> pending;
  pending.push_back("PENDING");
  return BuildStringArray(jni, pending);
}

jobjectArray JNICALL Native_InstallMethodProbe(
    JNIEnv* jni, jclass /*clazz*/, jstring j_probe_id, jstring j_class_sig,
    jstring j_method_name, jstring j_method_desc, jobjectArray j_var_filter,
    jint max_hits) {
  jvmtiEnv* jvmti = nullptr;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    jvmti = g_probe_jvmti;
  }
  if (jvmti == nullptr) {
    return BuildErrorResult(jni, "JVMTI probe engine is not initialized");
  }

  ActiveProbe probe;
  probe.probe_id = JStringToStd(jni, j_probe_id);
  probe.target_type = 0;
  probe.target_class_sig = JStringToStd(jni, j_class_sig);
  probe.target_method = JStringToStd(jni, j_method_name);
  probe.target_method_desc = JStringToStd(jni, j_method_desc);
  probe.var_filter = JStringArrayToVector(jni, j_var_filter);
  probe.max_hits = max_hits > 0 ? max_hits : 20;
  probe.pending = true;
  probe.watch_class_prepare = true;

  {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    {
      std::lock_guard<std::mutex> lock(g_probe_mutex);
      g_probes[probe.probe_id] = probe;
    }
    std::string mode_err;
    if (!ReconcilePhysicalStateUnderOpLock(jvmti, &mode_err)) {
      AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
      return BuildErrorResult(jni, mode_err);
    }
  }

  jint loaded_count = 0;
  jclass* loaded_classes = nullptr;
  const jvmtiError err = jvmti->GetLoadedClasses(&loaded_count, &loaded_classes);
  if (err != JVMTI_ERROR_NONE || loaded_classes == nullptr) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
    return BuildErrorResult(
        jni, "JVMTI GetLoadedClasses failed with error " + std::to_string(err));
  }

  // ClassLoader-aware scan: exact App ClassLoader > child of App > ancestor/bootstrap > unique other.
  jclass exact_app_match = nullptr;
  jclass child_app_match = nullptr;
  jclass ancestor_match = nullptr;
  std::vector<jclass> other_loader_matches;

  for (jint i = 0; i < loaded_count; ++i) {
    jclass klass = loaded_classes[i];
    bool keep_ref = false;
    char* sig = nullptr;
    if (jvmti->GetClassSignature(klass, &sig, nullptr) == JVMTI_ERROR_NONE &&
        sig != nullptr) {
      const bool is_match = (probe.target_class_sig == sig);
      jvmti->Deallocate(reinterpret_cast<unsigned char*>(sig));
      if (is_match) {
        const ClassLoaderTier tier = ClassifyClassLoader(jvmti, jni, klass);
        if (tier == kTierExactApp && exact_app_match == nullptr) {
          exact_app_match = klass;
          keep_ref = true;
        } else if (tier == kTierAppChild && child_app_match == nullptr) {
          child_app_match = klass;
          keep_ref = true;
        } else if (tier == kTierAppAncestor && ancestor_match == nullptr) {
          ancestor_match = klass;
          keep_ref = true;
        } else if (tier == kTierOther) {
          other_loader_matches.push_back(klass);
          keep_ref = true;
        }
      }
    }
    if (!keep_ref) {
      jni->DeleteLocalRef(klass);
    }
  }
  jvmti->Deallocate(reinterpret_cast<unsigned char*>(loaded_classes));

  jclass chosen_class = exact_app_match != nullptr
      ? exact_app_match
      : (child_app_match != nullptr ? child_app_match : ancestor_match);
  bool has_app_loader = false;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    has_app_loader = (g_app_class_loader != nullptr);
  }
  bool ambiguous_other_loaders = false;
  if (chosen_class == nullptr && !has_app_loader) {
    if (other_loader_matches.size() == 1) {
      chosen_class = other_loader_matches[0];
    } else if (other_loader_matches.size() > 1) {
      ambiguous_other_loaders = true;
    }
  }

  bool class_was_prepared = true;
  bool saw_uninstrumentable_only = false;
  std::vector<ResolvedLocationMeta> matched;
  if (chosen_class != nullptr && !ambiguous_other_loaders) {
    class_was_prepared = MatchMethodsOnClass(
        jvmti, chosen_class, probe.target_class_sig, probe.target_method,
        probe.target_method_desc, &matched, &saw_uninstrumentable_only);
  }

  if (exact_app_match != nullptr) jni->DeleteLocalRef(exact_app_match);
  if (child_app_match != nullptr) jni->DeleteLocalRef(child_app_match);
  if (ancestor_match != nullptr) jni->DeleteLocalRef(ancestor_match);
  for (size_t i = 0; i < other_loader_matches.size(); ++i) {
    jni->DeleteLocalRef(other_loader_matches[i]);
  }

  if (ambiguous_other_loaders) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
    return BuildErrorResult(
        jni, "Ambiguous class " + SignatureToDottedClassName(probe.target_class_sig) +
                 " defined in multiple non-application ClassLoaders");
  }

  if (chosen_class != nullptr && class_was_prepared && matched.empty()) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
    if (saw_uninstrumentable_only) {
      return BuildErrorResult(
          jni, "Cannot set breakpoint on abstract or native method '" +
                   probe.target_method + "' in " +
                   SignatureToDottedClassName(probe.target_class_sig));
    }
    return BuildErrorResult(
        jni, "Method '" + probe.target_method + probe.target_method_desc +
                 "' not found in loaded class " +
                 SignatureToDottedClassName(probe.target_class_sig));
  }

  if (!matched.empty()) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    std::string mount_err;
    if (!MountLocationsUnderOpLock(jvmti, probe.probe_id, matched,
                                   /*disable_class_prepare_on_success=*/true,
                                   nullptr, &mount_err)) {
      AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
      return BuildErrorResult(jni, mount_err);
    }
  }

  return FinalizeInstallResult(jvmti, jni, probe.probe_id);
}

jobjectArray JNICALL Native_InstallLineProbe(
    JNIEnv* jni, jclass /*clazz*/, jstring j_probe_id, jstring j_source_file,
    jstring j_package_prefix, jint line_number, jobjectArray j_var_filter,
    jint max_hits) {
  jvmtiEnv* jvmti = nullptr;
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    jvmti = g_probe_jvmti;
  }
  if (jvmti == nullptr) {
    return BuildErrorResult(jni, "JVMTI probe engine is not initialized");
  }

  ActiveProbe probe;
  probe.probe_id = JStringToStd(jni, j_probe_id);
  probe.target_type = 1;
  probe.target_source_file = ExtractBaseName(JStringToStd(jni, j_source_file));
  probe.target_class_sig = NormalizePackagePrefix(JStringToStd(jni, j_package_prefix));
  probe.target_line = line_number;
  probe.var_filter = JStringArrayToVector(jni, j_var_filter);
  probe.max_hits = max_hits > 0 ? max_hits : 20;
  probe.pending = true;
  probe.watch_class_prepare = true;

  {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    {
      std::lock_guard<std::mutex> lock(g_probe_mutex);
      g_probes[probe.probe_id] = probe;
    }
    std::string mode_err;
    if (!ReconcilePhysicalStateUnderOpLock(jvmti, &mode_err)) {
      AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
      return BuildErrorResult(jni, mode_err);
    }
  }

  jint loaded_count = 0;
  jclass* loaded_classes = nullptr;
  const jvmtiError err = jvmti->GetLoadedClasses(&loaded_count, &loaded_classes);
  if (err != JVMTI_ERROR_NONE || loaded_classes == nullptr) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
    return BuildErrorResult(
        jni, "JVMTI GetLoadedClasses failed with error " + std::to_string(err));
  }

  std::vector<ResolvedLocationMeta> matched;
  for (jint i = 0; i < loaded_count; ++i) {
    jclass klass = loaded_classes[i];
    char* sig = nullptr;
    if (jvmti->GetClassSignature(klass, &sig, nullptr) == JVMTI_ERROR_NONE &&
        sig != nullptr) {
      const std::string class_sig(sig);
      jvmti->Deallocate(reinterpret_cast<unsigned char*>(sig));
      MatchLineOnClass(jvmti, klass, class_sig, probe.target_source_file,
                       probe.target_class_sig, probe.target_line, &matched);
    }
    jni->DeleteLocalRef(klass);
  }
  jvmti->Deallocate(reinterpret_cast<unsigned char*>(loaded_classes));

  if (!matched.empty()) {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    std::string mount_err;
    if (!MountLocationsUnderOpLock(jvmti, probe.probe_id, matched,
                                   /*disable_class_prepare_on_success=*/false,
                                   nullptr, &mount_err)) {
      AbortPendingProbeUnderOpLock(jvmti, probe.probe_id);
      return BuildErrorResult(jni, mount_err);
    }
  }

  return FinalizeInstallResult(jvmti, jni, probe.probe_id);
}

jstring JNICALL Native_RemoveProbe(JNIEnv* jni, jclass /*clazz*/, jstring j_probe_id) {
  jvmtiEnv* jvmti = nullptr;
  const std::string probe_id = JStringToStd(jni, j_probe_id);
  std::string clear_error;

  {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    {
      std::lock_guard<std::mutex> lock(g_probe_mutex);
      jvmti = g_probe_jvmti;
      std::unordered_map<std::string, ActiveProbe>::iterator it = g_probes.find(probe_id);
      if (it != g_probes.end()) {
        DetachProbeLocationsLocked(it->second);
        g_probes.erase(it);
      }
    }

    if (jvmti != nullptr) {
      ReconcilePhysicalStateUnderOpLock(jvmti, &clear_error);
    }
  }

  if (!clear_error.empty()) {
    return jni->NewStringUTF(("ERROR\t" + clear_error).c_str());
  }
  return jni->NewStringUTF("OK");
}

jstring JNICALL Native_RemoveAllProbes(JNIEnv* jni, jclass /*clazz*/) {
  jvmtiEnv* jvmti = nullptr;
  std::string clear_error;

  {
    std::lock_guard<std::mutex> op_lock(g_bp_op_mutex);
    {
      std::lock_guard<std::mutex> lock(g_probe_mutex);
      jvmti = g_probe_jvmti;
      for (std::map<BpLocationKey, BpLocationState>::iterator it = g_bp_states.begin();
           it != g_bp_states.end(); ++it) {
        it->second.refcount = 0;
      }
      g_probes.clear();
      g_location_to_probes.clear();
    }

    if (jvmti != nullptr) {
      ReconcilePhysicalStateUnderOpLock(jvmti, &clear_error);
    }
  }

  if (!clear_error.empty()) {
    return jni->NewStringUTF(("ERROR\t" + clear_error).c_str());
  }
  return jni->NewStringUTF("OK");
}

void JNICALL Native_EnterInternalOperation(JNIEnv* /*jni*/, jclass /*clazz*/) {
  t_internal_suppression_depth += 1;
}

void JNICALL Native_ExitInternalOperation(JNIEnv* /*jni*/, jclass /*clazz*/) {
  if (t_internal_suppression_depth > 0) {
    t_internal_suppression_depth -= 1;
  }
}

}  // namespace

jint HandleProbeInit(jvmtiEnv* jvmti, JNIEnv* jni) {
  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    if (g_probe_initialized) {
      __android_log_print(ANDROID_LOG_INFO, kProbeTag,
                          "JVMTI probe environment already initialized; disposing duplicate env");
      jvmti->DisposeEnvironment();
      return JNI_OK;
    }
  }

  jvmtiCapabilities caps;
  std::memset(&caps, 0, sizeof(caps));
  caps.can_generate_breakpoint_events = 1;
  caps.can_get_line_numbers = 1;
  caps.can_get_source_file_name = 1;
  caps.can_access_local_variables = 1;

  jvmtiError err = jvmti->AddCapabilities(&caps);
  if (err != JVMTI_ERROR_NONE) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "AddCapabilities for probe failed: %d", err);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  jvmtiEventCallbacks callbacks;
  std::memset(&callbacks, 0, sizeof(callbacks));
  callbacks.Breakpoint = &OnBreakpoint;
  callbacks.ClassPrepare = &OnClassPrepare;
  err = jvmti->SetEventCallbacks(&callbacks, sizeof(callbacks));
  if (err != JVMTI_ERROR_NONE) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "SetEventCallbacks for probe failed: %d", err);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  if (jni->PushLocalFrame(16) < 0) {
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  std::string loader_err;
  jobject app_loader = GetApplicationClassLoader(jni, &loader_err);
  if (app_loader == nullptr) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "Failed to resolve Application ClassLoader: %s",
                        loader_err.c_str());
    jni->PopLocalFrame(nullptr);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  jclass cl_cls = jni->FindClass("java/lang/ClassLoader");
  jmethodID load_class_mid = cl_cls == nullptr ? nullptr :
      jni->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
  jmethodID get_parent_mid = cl_cls == nullptr ? nullptr :
      jni->GetMethodID(cl_cls, "getParent", "()Ljava/lang/ClassLoader;");
  jstring bridge_name = jni->NewStringUTF(kBridgeClassNameDotted);
  jclass bridge_local = (load_class_mid == nullptr || bridge_name == nullptr) ? nullptr :
      static_cast<jclass>(jni->CallObjectMethod(app_loader, load_class_mid, bridge_name));
  if (jni->ExceptionCheck() || bridge_local == nullptr) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "Failed to load JvmtiProbeBridge from Application ClassLoader");
    if (jni->ExceptionCheck()) {
      jni->ExceptionDescribe();
      jni->ExceptionClear();
    }
    jni->PopLocalFrame(nullptr);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  jmethodID on_hit_mid = jni->GetStaticMethodID(
      bridge_local, "onBreakpointHit",
      "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
      "Ljava/lang/String;ILjava/lang/Object;[Ljava/lang/String;[Ljava/lang/Object;I)V");
  jmethodID on_activated_mid = jni->GetStaticMethodID(
      bridge_local, "onProbeActivated",
      "(Ljava/lang/String;[Ljava/lang/String;)V");
  jmethodID on_failed_mid = jni->GetStaticMethodID(
      bridge_local, "onProbeFailed",
      "(Ljava/lang/String;Ljava/lang/String;)V");
  jmethodID mark_ready_mid = jni->GetStaticMethodID(
      bridge_local, "markNativeReady", "()V");
  if (jni->ExceptionCheck() || on_hit_mid == nullptr ||
      on_activated_mid == nullptr || on_failed_mid == nullptr ||
      mark_ready_mid == nullptr) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "Failed to resolve JvmtiProbeBridge callback methods");
    if (jni->ExceptionCheck()) {
      jni->ExceptionDescribe();
      jni->ExceptionClear();
    }
    jni->PopLocalFrame(nullptr);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  JNINativeMethod native_methods[] = {
      {
          const_cast<char*>("nativeInstallMethodProbe"),
          const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                            "Ljava/lang/String;[Ljava/lang/String;I)[Ljava/lang/String;"),
          reinterpret_cast<void*>(&Native_InstallMethodProbe),
      },
      {
          const_cast<char*>("nativeInstallLineProbe"),
          const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                            "I[Ljava/lang/String;I)[Ljava/lang/String;"),
          reinterpret_cast<void*>(&Native_InstallLineProbe),
      },
      {
          const_cast<char*>("nativeRemoveProbe"),
          const_cast<char*>("(Ljava/lang/String;)Ljava/lang/String;"),
          reinterpret_cast<void*>(&Native_RemoveProbe),
      },
      {
          const_cast<char*>("nativeRemoveAllProbes"),
          const_cast<char*>("()Ljava/lang/String;"),
          reinterpret_cast<void*>(&Native_RemoveAllProbes),
      },
      {
          const_cast<char*>("nativeEnterInternalOperation"),
          const_cast<char*>("()V"),
          reinterpret_cast<void*>(&Native_EnterInternalOperation),
      },
      {
          const_cast<char*>("nativeExitInternalOperation"),
          const_cast<char*>("()V"),
          reinterpret_cast<void*>(&Native_ExitInternalOperation),
      },
  };

  if (jni->RegisterNatives(bridge_local, native_methods,
                           static_cast<jint>(sizeof(native_methods) /
                                             sizeof(native_methods[0]))) != JNI_OK ||
      jni->ExceptionCheck()) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "RegisterNatives on JvmtiProbeBridge failed");
    if (jni->ExceptionCheck()) {
      jni->ExceptionDescribe();
      jni->ExceptionClear();
    }
    jni->PopLocalFrame(nullptr);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  if (!InitBoxedPrimitives(jni)) {
    __android_log_print(ANDROID_LOG_ERROR, kProbeTag,
                        "Failed to cache Java primitive wrapper classes");
    jni->PopLocalFrame(nullptr);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  jclass bridge_global = static_cast<jclass>(jni->NewGlobalRef(bridge_local));
  jobject app_loader_global = jni->NewGlobalRef(app_loader);
  if (bridge_global == nullptr || app_loader_global == nullptr) {
    if (bridge_global != nullptr) jni->DeleteGlobalRef(bridge_global);
    if (app_loader_global != nullptr) jni->DeleteGlobalRef(app_loader_global);
    jni->PopLocalFrame(nullptr);
    jvmti->DisposeEnvironment();
    return JNI_OK;
  }

  {
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    if (g_probe_initialized) {
      jni->DeleteGlobalRef(bridge_global);
      jni->DeleteGlobalRef(app_loader_global);
      jni->PopLocalFrame(nullptr);
      jvmti->DisposeEnvironment();
      return JNI_OK;
    }
    g_probe_jvmti = jvmti;
    g_bridge_class = bridge_global;
    g_app_class_loader = app_loader_global;
    g_get_parent_mid = get_parent_mid;
    g_on_breakpoint_hit = on_hit_mid;
    g_on_probe_activated = on_activated_mid;
    g_on_probe_failed = on_failed_mid;
    g_probe_initialized = true;
  }

  jni->CallStaticVoidMethod(bridge_global, mark_ready_mid);
  if (jni->ExceptionCheck()) {
    jni->ExceptionDescribe();
    jni->ExceptionClear();
  }

  jni->PopLocalFrame(nullptr);
  __android_log_print(ANDROID_LOG_INFO, kProbeTag,
                      "JVMTI breakpoint probe engine initialized successfully");
  return JNI_OK;
}
