package com.efxcreator.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 같은 폴더의 임시 파일에 끝까지 쓰고 디스크에 내린 뒤 rename 으로 바꿔치기한다.
 * 쓰는 도중 앱이 죽거나 저장 공간이 부족해도 기존 파일이 반쯤 쓰인 채 남지 않는다
 * (같은 파일 시스템 안의 rename 은 원자적이다).
 */
internal fun File.writeAtomically(write: (FileOutputStream) -> Unit) {
    val dir = absoluteFile.parentFile ?: throw IOException("no parent folder: $path")
    dir.mkdirs()
    val tmp = File.createTempFile("$name.", ".tmp", dir)
    try {
        FileOutputStream(tmp).use { out ->
            write(out)
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(this)) throw IOException("cannot replace $path")
    } catch (e: Throwable) {
        tmp.delete()
        throw e
    }
}

internal fun File.writeTextAtomically(text: String) =
    writeAtomically { it.write(text.toByteArray(Charsets.UTF_8)) }

internal fun File.writeBytesAtomically(bytes: ByteArray) =
    writeAtomically { it.write(bytes) }
