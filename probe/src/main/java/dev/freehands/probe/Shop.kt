package dev.freehands.probe

import android.annotation.TargetApi
import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver

/** What this app offers to be called directly, without its screen. What they are for is in assets/app_functions_v2.xml. */
@TargetApi(36)
class Shop : AppFunctionService() {
    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest, callingPackage: String, callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal, callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        val given = request.parameters
        val item = given.getPropertyString("item").orEmpty()
        State.values["caller"] = callingPackage
        val answer = when (request.functionIdentifier.substringAfter('#')) {
            // The system does not check what it hands on.
            "queryStock" -> if (item.isEmpty()) return callback.onError(AppFunctionException(AppFunctionException.ERROR_INVALID_ARGUMENT, "缺少参数 item")) else { State.add("queries"); if ("牛肉饭" in item) "牛肉饭还有 7 份，每份 18 元" else "没有$item" }
            "addToCart" -> {
                val count = given.getPropertyLong("count").toInt().coerceAtLeast(1)
                State.values["cart"] = "$item×$count"
                "已把 $count 份${item}加进购物车"
            }
            "sendMessage" -> {
                State.add("messages")
                State.values["message"] = "${given.getPropertyString("to")}：${given.getPropertyString("text")}"
                "已发送"
            }
            else -> {
                State.add("refusals")
                return callback.onError(AppFunctionException(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, "导航服务没有准备好"))
            }
        }
        val result = GenericDocument.Builder<GenericDocument.Builder<*>>("", "", "").setPropertyString(ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE, answer).build()
        callback.onResult(ExecuteAppFunctionResponse(result))
    }
}
