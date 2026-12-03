// fd_sqlite_jni.cpp — Read-only pread()-VFS SQLite JNI bridge for hoshi-card's
// enrichment pack (hoshi-pack.sqlite) and sentence accent table (jrp-accent.sqlite).
// Opens ParcelFileDescriptors handed over by Hoshi Reader's ContentProvider in place
// without copying or relying on /proc/self/fd path resolution.

#include "fd_sqlite_vfs.h"

#include <jni.h>
#include <sqlite3.h>
#include <unistd.h>

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

namespace {

struct FdDbHandle {
    chimahon::fd_sqlite::FdSource source;
    sqlite3* db;
};

FdDbHandle* asHandle(jlong h) {
    return reinterpret_cast<FdDbHandle*>(static_cast<uintptr_t>(h));
}

jstring columnToJString(JNIEnv* env, sqlite3_stmt* stmt, int col) {
    if (sqlite3_column_type(stmt, col) == SQLITE_NULL) return nullptr;
    const auto* text = reinterpret_cast<const char*>(sqlite3_column_text(stmt, col));
    return env->NewStringUTF(text ? text : "");
}

jbyteArray columnToJByteArray(JNIEnv* env, sqlite3_stmt* stmt, int col) {
    const void* blob = sqlite3_column_blob(stmt, col);
    const int size = sqlite3_column_bytes(stmt, col);
    jbyteArray arr = env->NewByteArray(size > 0 ? size : 0);
    if (arr && blob && size > 0) {
        env->SetByteArrayRegion(arr, 0, size, static_cast<const jbyte*>(blob));
    }
    return arr;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeOpen(JNIEnv* /*env*/, jobject /*thiz*/, jint fd, jlong size) {
    if (fd < 0 || size <= 0) {
        if (fd >= 0) close(fd);
        return 0;
    }
    auto* handle = new FdDbHandle{
        .source = chimahon::fd_sqlite::FdSource{fd, static_cast<sqlite3_int64>(size)},
        .db = nullptr,
    };
    const int rc = chimahon::fd_sqlite::openReadOnly(&handle->source, &handle->db);
    if (rc != SQLITE_OK || !handle->db) {
        if (handle->db) sqlite3_close(handle->db);
        close(handle->source.fd);
        delete handle;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeClose(JNIEnv* /*env*/, jobject /*thiz*/, jlong h) {
    auto* handle = asHandle(h);
    if (!handle) return;
    if (handle->db) sqlite3_close(handle->db);
    if (handle->source.fd >= 0) close(handle->source.fd);
    delete handle;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeReadPackMeta(JNIEnv* env, jobject /*thiz*/, jlong h) {
    auto* handle = asHandle(h);
    if (!handle || !handle->db) return nullptr;

    sqlite3_stmt* stmt = nullptr;
    if (sqlite3_prepare_v2(handle->db, "SELECT key, value FROM meta", -1, &stmt, nullptr) != SQLITE_OK) {
        return nullptr;
    }

    struct MetaEntry {
        std::string key;
        bool isBlob;
        std::string text;
        std::vector<unsigned char> blob;
    };
    std::vector<MetaEntry> rows;
    bool ok = true;
    while (true) {
        const int step = sqlite3_step(stmt);
        if (step == SQLITE_DONE) break;
        if (step != SQLITE_ROW) {
            ok = false;
            break;
        }
        const auto* rawKey = reinterpret_cast<const char*>(sqlite3_column_text(stmt, 0));
        if (!rawKey) continue;
        MetaEntry entry;
        entry.key = rawKey;
        if (entry.key == "zdict") {
            entry.isBlob = true;
            const auto* rawBlob = static_cast<const unsigned char*>(sqlite3_column_blob(stmt, 1));
            const int len = sqlite3_column_bytes(stmt, 1);
            if (rawBlob && len > 0) {
                entry.blob.assign(rawBlob, rawBlob + len);
            }
        } else {
            entry.isBlob = false;
            const auto* rawVal = reinterpret_cast<const char*>(sqlite3_column_text(stmt, 1));
            if (rawVal) entry.text = rawVal;
        }
        rows.push_back(std::move(entry));
    }
    sqlite3_finalize(stmt);
    if (!ok) return nullptr;

    jclass objCls = env->FindClass("java/lang/Object");
    if (!objCls) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(rows.size() * 2), objCls, nullptr);
    env->DeleteLocalRef(objCls);
    if (!result) return nullptr;

    for (size_t i = 0; i < rows.size(); ++i) {
        jstring jKey = env->NewStringUTF(rows[i].key.c_str());
        env->SetObjectArrayElement(result, static_cast<jsize>(i * 2), jKey);
        env->DeleteLocalRef(jKey);

        if (rows[i].isBlob) {
            jbyteArray jBlob = env->NewByteArray(static_cast<jsize>(rows[i].blob.size()));
            if (jBlob && !rows[i].blob.empty()) {
                env->SetByteArrayRegion(jBlob, 0, static_cast<jsize>(rows[i].blob.size()),
                                        reinterpret_cast<const jbyte*>(rows[i].blob.data()));
            }
            env->SetObjectArrayElement(result, static_cast<jsize>(i * 2 + 1), jBlob);
            if (jBlob) env->DeleteLocalRef(jBlob);
        } else {
            jstring jVal = env->NewStringUTF(rows[i].text.c_str());
            env->SetObjectArrayElement(result, static_cast<jsize>(i * 2 + 1), jVal);
            env->DeleteLocalRef(jVal);
        }
    }
    return result;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeQueryPackRow(
    JNIEnv* env, jobject /*thiz*/, jlong h, jstring jTerm, jstring jReading) {
    auto* handle = asHandle(h);
    if (!handle || !handle->db || !jTerm || !jReading) return nullptr;

    const char* term = env->GetStringUTFChars(jTerm, nullptr);
    const char* reading = env->GetStringUTFChars(jReading, nullptr);

    jobjectArray result = nullptr;
    sqlite3_stmt* stmt = nullptr;
    constexpr char sql[] =
        "SELECT reading, data FROM entries WHERE term = ? ORDER BY reading = ? DESC, rowid LIMIT 1";
    if (sqlite3_prepare_v2(handle->db, sql, -1, &stmt, nullptr) == SQLITE_OK) {
        sqlite3_bind_text(stmt, 1, term, -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(stmt, 2, reading, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(stmt) == SQLITE_ROW) {
            jclass objCls = env->FindClass("java/lang/Object");
            if (objCls) {
                result = env->NewObjectArray(2, objCls, nullptr);
                env->DeleteLocalRef(objCls);
                if (result) {
                    jstring outReading = columnToJString(env, stmt, 0);
                    jbyteArray outData = columnToJByteArray(env, stmt, 1);
                    env->SetObjectArrayElement(result, 0, outReading);
                    env->SetObjectArrayElement(result, 1, outData);
                    if (outReading) env->DeleteLocalRef(outReading);
                    if (outData) env->DeleteLocalRef(outData);
                }
            }
        }
        sqlite3_finalize(stmt);
    }

    env->ReleaseStringUTFChars(jTerm, term);
    env->ReleaseStringUTFChars(jReading, reading);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeReadAccentFormat(JNIEnv* /*env*/, jobject /*thiz*/, jlong h) {
    auto* handle = asHandle(h);
    if (!handle || !handle->db) return -1;

    sqlite3_stmt* stmt = nullptr;
    jint format = -1;
    if (sqlite3_prepare_v2(handle->db, "SELECT value FROM meta WHERE key = 'format'", -1, &stmt, nullptr) == SQLITE_OK) {
        if (sqlite3_step(stmt) == SQLITE_ROW) {
            const auto* val = reinterpret_cast<const char*>(sqlite3_column_text(stmt, 0));
            if (val) format = static_cast<jint>(std::atoi(val));
        }
        sqlite3_finalize(stmt);
    }
    return format;
}

extern "C" JNIEXPORT jstring JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeQueryAccentPositions(
    JNIEnv* env, jobject /*thiz*/, jlong h, jstring jLemma, jstring jReading) {
    auto* handle = asHandle(h);
    if (!handle || !handle->db || !jLemma || !jReading) return nullptr;

    const char* lemma = env->GetStringUTFChars(jLemma, nullptr);
    const char* reading = env->GetStringUTFChars(jReading, nullptr);

    jstring result = nullptr;
    sqlite3_stmt* stmt = nullptr;
    if (sqlite3_prepare_v2(handle->db, "SELECT positions FROM accent WHERE lemma = ? AND reading = ?",
                           -1, &stmt, nullptr) == SQLITE_OK) {
        sqlite3_bind_text(stmt, 1, lemma, -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(stmt, 2, reading, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(stmt) == SQLITE_ROW) {
            result = columnToJString(env, stmt, 0);
        }
        sqlite3_finalize(stmt);
    }

    env->ReleaseStringUTFChars(jLemma, lemma);
    env->ReleaseStringUTFChars(jReading, reading);
    return result;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeQueryAccentReadings(
    JNIEnv* env, jobject /*thiz*/, jlong h, jstring jLemma) {
    auto* handle = asHandle(h);
    if (!handle || !handle->db || !jLemma) return nullptr;

    const char* lemma = env->GetStringUTFChars(jLemma, nullptr);
    std::vector<std::pair<std::string, std::string>> rows;

    sqlite3_stmt* stmt = nullptr;
    if (sqlite3_prepare_v2(handle->db, "SELECT reading, positions FROM accent WHERE lemma = ? ORDER BY rowid",
                           -1, &stmt, nullptr) == SQLITE_OK) {
        sqlite3_bind_text(stmt, 1, lemma, -1, SQLITE_TRANSIENT);
        while (sqlite3_step(stmt) == SQLITE_ROW) {
            const auto* reading = reinterpret_cast<const char*>(sqlite3_column_text(stmt, 0));
            const auto* positions = reinterpret_cast<const char*>(sqlite3_column_text(stmt, 1));
            rows.emplace_back(reading ? reading : "", positions ? positions : "");
        }
        sqlite3_finalize(stmt);
    }
    env->ReleaseStringUTFChars(jLemma, lemma);

    jclass strCls = env->FindClass("java/lang/String");
    if (!strCls) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(rows.size() * 2), strCls, nullptr);
    env->DeleteLocalRef(strCls);
    if (!result) return nullptr;

    for (size_t i = 0; i < rows.size(); ++i) {
        jstring r = env->NewStringUTF(rows[i].first.c_str());
        jstring p = env->NewStringUTF(rows[i].second.c_str());
        env->SetObjectArrayElement(result, static_cast<jsize>(i * 2), r);
        env->SetObjectArrayElement(result, static_cast<jsize>(i * 2 + 1), p);
        env->DeleteLocalRef(r);
        env->DeleteLocalRef(p);
    }
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_chimahon_hoshi_FdSqliteBridge_nativeQueryAccentByReading(
    JNIEnv* env, jobject /*thiz*/, jlong h, jstring jReading) {
    auto* handle = asHandle(h);
    if (!handle || !handle->db || !jReading) return nullptr;

    const char* reading = env->GetStringUTFChars(jReading, nullptr);
    jstring result = nullptr;
    sqlite3_stmt* stmt = nullptr;
    if (sqlite3_prepare_v2(handle->db, "SELECT positions FROM by_reading WHERE reading = ?",
                           -1, &stmt, nullptr) == SQLITE_OK) {
        sqlite3_bind_text(stmt, 1, reading, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(stmt) == SQLITE_ROW) {
            result = columnToJString(env, stmt, 0);
        }
        sqlite3_finalize(stmt);
    }
    env->ReleaseStringUTFChars(jReading, reading);
    return result;
}
