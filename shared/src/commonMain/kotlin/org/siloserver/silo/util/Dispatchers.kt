package org.siloserver.silo.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
