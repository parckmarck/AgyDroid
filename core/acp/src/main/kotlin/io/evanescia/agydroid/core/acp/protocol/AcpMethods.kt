package io.evanescia.agydroid.core.acp.protocol

object AcpMethods {
    const val SUPPORTED_PROTOCOL_VERSION = 1

    const val INITIALIZE = "initialize"
    const val AUTHENTICATE = "authenticate"
    const val LOGOUT = "logout"
    const val SESSION_NEW = "session/new"
    const val SESSION_LOAD = "session/load"
    const val SESSION_RESUME = "session/resume"
    const val SESSION_LIST = "session/list"
    const val SESSION_CLOSE = "session/close"
    const val SESSION_SET_CONFIG_OPTION = "session/set_config_option"
    const val SESSION_SET_MODEL = "session/set_model"
    const val SESSION_PROMPT = "session/prompt"
    const val SESSION_CANCEL = "session/cancel"
    const val SESSION_UPDATE = "session/update"
    const val SESSION_REQUEST_PERMISSION = "session/request_permission"
}
