/*
 * Copyright 2026 Cyface GmbH
 *
 * This file is part of the Cyface App for Android.
 *
 * The Cyface App for Android is free software: you can redistribute it and/or
 * modify it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The Cyface App for Android is distributed in the hope that it will be
 * useful, but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with the Cyface App for Android. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package de.cyface.app.digural.upload

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests the folder paths of the [WebdavUploader].
 */
class WebdavUploaderTest {

    @Test
    fun singleFolder() {
        val result =
            WebdavUploader.baseDirectories(API, LOGIN, "digural-upload")

        assertEquals(listOf("$USER_ROOT/digural-upload"), result)
    }

    @Test
    fun nestedFolder() {
        val result = WebdavUploader.baseDirectories(API, LOGIN, "a/b/c")

        assertEquals(
            listOf("$USER_ROOT/a", "$USER_ROOT/a/b", "$USER_ROOT/a/b/c"),
            result,
        )
    }

    @Test
    fun ignoresSurplusSlashes() {
        val result = WebdavUploader.baseDirectories(API, LOGIN, "/a//b/")

        assertEquals(listOf("$USER_ROOT/a", "$USER_ROOT/a/b"), result)
    }

    @Test
    fun apiWithTrailingSlash() {
        val result = WebdavUploader.baseDirectories("$API/", LOGIN, "a")

        assertEquals(listOf("$USER_ROOT/a"), result)
    }

    @Test
    fun trimsSpacesAroundSlashes() {
        val result = WebdavUploader.baseDirectories(API, LOGIN, " a / b ")

        assertEquals(listOf("$USER_ROOT/a", "$USER_ROOT/a/b"), result)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyFolder() {
        WebdavUploader.baseDirectories(API, LOGIN, " / ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUrlCharacters() {
        WebdavUploader.baseDirectories(API, LOGIN, "uploads#2026")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsParentFolder() {
        WebdavUploader.baseDirectories(API, LOGIN, "../shared")
    }

    companion object {
        private const val API = "https://example.com/remote.php/dav"
        private const val LOGIN = "user"
        private const val USER_ROOT = "$API/files/$LOGIN"
    }
}
