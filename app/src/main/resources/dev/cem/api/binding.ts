/**
 * Generated from Chromium 52bdd21723d5db0c9ab11716d38feac74828cf84 (158.0.8127.42) by tools/generate_schema_inventory.py.
 * Generic Promise/Callback binding. It dispatches only through an
 * injected dispatcher and never turns a declaration into an implementation.
 */

export interface ApiError {
  readonly code: string;
  readonly message: string;
}

export interface ApiRequest {
  readonly namespace: string;
  readonly method: string;
  readonly fullName: string;
  readonly parameters: Readonly<Record<string, unknown>>;
}

export type ApiOutcome =
  | { readonly ok: true; readonly value: unknown }
  | { readonly ok: false; readonly error: ApiError };

export type ApiCallbackResult = ApiOutcome;

export interface ApiDispatcher {
  dispatch(request: ApiRequest): Promise<ApiOutcome>;
}

export const REGISTERED_METHODS: ReadonlySet<string> = new Set([
  "action.disable", "action.enable", "action.getBadgeBackgroundColor", "action.getBadgeText", "action.getBadgeTextColor", "action.getPopup", "action.getTitle", "action.getUserSettings", "action.isEnabled", "action.openPopup", "action.setBadgeBackgroundColor", "action.setBadgeText", "action.setBadgeTextColor", "action.setIcon", "action.setPopup", "action.setTitle", "alarms.clear", "alarms.clearAll", "alarms.create", "alarms.get", "alarms.getAll", "commands.getAll", "contextMenus.create", "contextMenus.remove", "contextMenus.removeAll", "contextMenus.update", "cookies.get", "cookies.getAll", "cookies.getAllCookieStores", "cookies.getPartitionKey", "cookies.remove", "cookies.set", "declarativeNetRequest.getAvailableStaticRuleCount", "declarativeNetRequest.getDisabledRuleIds", "declarativeNetRequest.getDynamicRules", "declarativeNetRequest.getEnabledRulesets", "declarativeNetRequest.getMatchedRules", "declarativeNetRequest.getSessionRules", "declarativeNetRequest.isRegexSupported", "declarativeNetRequest.setExtensionActionOptions", "declarativeNetRequest.testMatchOutcome", "declarativeNetRequest.updateDynamicRules", "declarativeNetRequest.updateEnabledRulesets", "declarativeNetRequest.updateSessionRules", "declarativeNetRequest.updateStaticRules", "downloads.acceptDanger", "downloads.cancel", "downloads.download", "downloads.erase", "downloads.getFileIcon", "downloads.open", "downloads.pause", "downloads.removeFile", "downloads.resume", "downloads.search", "downloads.setShelfEnabled", "downloads.setUiOptions", "downloads.show", "downloads.showDefaultFolder", "events.Event.addListener", "events.Event.addRules", "events.Event.getRules", "events.Event.hasListener", "events.Event.hasListeners", "events.Event.removeListener", "events.Event.removeRules", "extension.getBackgroundPage", "extension.getExtensionTabs", "extension.getURL", "extension.getViews", "extension.isAllowedFileSchemeAccess", "extension.isAllowedIncognitoAccess", "extension.sendRequest", "extension.setUpdateUrlData", "i18n.detectLanguage", "i18n.getAcceptLanguages", "i18n.getMessage", "i18n.getUILanguage", "management.createAppShortcut", "management.generateAppForLink", "management.get", "management.getAll", "management.getPermissionWarningsById", "management.getPermissionWarningsByManifest", "management.getSelf", "management.installReplacementWebApp", "management.launchApp", "management.setEnabled", "management.setLaunchType", "management.uninstall", "management.uninstallSelf", "notifications.clear", "notifications.create", "notifications.getAll", "notifications.getPermissionLevel", "notifications.update", "permissions.addHostAccessRequest", "permissions.contains", "permissions.getAll", "permissions.remove", "permissions.removeHostAccessRequest", "permissions.request", "runtime.connect", "runtime.connectNative", "runtime.getBackgroundPage", "runtime.getContexts", "runtime.getManifest", "runtime.getPackageDirectoryEntry", "runtime.getPlatformInfo", "runtime.getURL", "runtime.getVersion", "runtime.markListenerRegistrationComplete", "runtime.openOptionsPage", "runtime.reload", "runtime.requestUpdateCheck", "runtime.restart", "runtime.restartAfterDelay", "runtime.sendMessage", "runtime.sendNativeMessage", "runtime.setUninstallURL", "scripting.executeScript", "scripting.getRegisteredContentScripts", "scripting.insertCSS", "scripting.registerContentScripts", "scripting.removeCSS", "scripting.unregisterContentScripts", "scripting.updateContentScripts", "storage.StorageArea.clear", "storage.StorageArea.get", "storage.StorageArea.getBytesInUse", "storage.StorageArea.getKeys", "storage.StorageArea.remove", "storage.StorageArea.set", "storage.StorageArea.setAccessLevel", "tabs.captureVisibleTab", "tabs.connect", "tabs.create", "tabs.createSplit", "tabs.detectLanguage", "tabs.discard", "tabs.duplicate", "tabs.executeScript", "tabs.get", "tabs.getAllInWindow", "tabs.getCurrent", "tabs.getSelected", "tabs.getZoom", "tabs.getZoomSettings", "tabs.goBack", "tabs.goForward", "tabs.group", "tabs.highlight", "tabs.insertCSS", "tabs.move", "tabs.query", "tabs.reload", "tabs.remove", "tabs.removeCSS", "tabs.sendMessage", "tabs.sendRequest", "tabs.setZoom", "tabs.setZoomSettings", "tabs.ungroup", "tabs.unsplit", "tabs.update", "userScripts.configureWorld", "userScripts.execute", "userScripts.getScripts", "userScripts.getWorldConfigurations", "userScripts.register", "userScripts.resetWorldConfiguration", "userScripts.unregister", "userScripts.update", "webNavigation.getAllFrames", "webNavigation.getFrame", "webRequest.handlerBehaviorChanged"
]);

const REQUIRED_PARAMETERS: Readonly<Record<string, readonly string[]>> = {
  "action.disable": [],
  "action.enable": [],
  "action.getBadgeBackgroundColor": ["details"],
  "action.getBadgeText": ["details"],
  "action.getBadgeTextColor": ["details"],
  "action.getPopup": ["details"],
  "action.getTitle": ["details"],
  "action.getUserSettings": [],
  "action.isEnabled": [],
  "action.openPopup": [],
  "action.setBadgeBackgroundColor": ["details"],
  "action.setBadgeText": ["details"],
  "action.setBadgeTextColor": ["details"],
  "action.setIcon": ["details"],
  "action.setPopup": ["details"],
  "action.setTitle": ["details"],
  "alarms.clear": [],
  "alarms.clearAll": [],
  "alarms.create": ["alarmInfo"],
  "alarms.get": [],
  "alarms.getAll": [],
  "commands.getAll": [],
  "contextMenus.create": ["createProperties"],
  "contextMenus.remove": ["menuItemId"],
  "contextMenus.removeAll": [],
  "contextMenus.update": ["id", "updateProperties"],
  "cookies.get": ["details"],
  "cookies.getAll": ["details"],
  "cookies.getAllCookieStores": [],
  "cookies.getPartitionKey": ["details"],
  "cookies.remove": ["details"],
  "cookies.set": ["details"],
  "declarativeNetRequest.getAvailableStaticRuleCount": [],
  "declarativeNetRequest.getDisabledRuleIds": ["options"],
  "declarativeNetRequest.getDynamicRules": [],
  "declarativeNetRequest.getEnabledRulesets": [],
  "declarativeNetRequest.getMatchedRules": [],
  "declarativeNetRequest.getSessionRules": [],
  "declarativeNetRequest.isRegexSupported": ["regexOptions"],
  "declarativeNetRequest.setExtensionActionOptions": ["options"],
  "declarativeNetRequest.testMatchOutcome": ["request"],
  "declarativeNetRequest.updateDynamicRules": ["options"],
  "declarativeNetRequest.updateEnabledRulesets": ["options"],
  "declarativeNetRequest.updateSessionRules": ["options"],
  "declarativeNetRequest.updateStaticRules": ["options"],
  "downloads.acceptDanger": ["downloadId"],
  "downloads.cancel": ["downloadId"],
  "downloads.download": ["options"],
  "downloads.erase": ["query"],
  "downloads.getFileIcon": ["downloadId"],
  "downloads.open": ["downloadId"],
  "downloads.pause": ["downloadId"],
  "downloads.removeFile": ["downloadId"],
  "downloads.resume": ["downloadId"],
  "downloads.search": ["query"],
  "downloads.setShelfEnabled": ["enabled"],
  "downloads.setUiOptions": ["options"],
  "downloads.show": ["downloadId"],
  "downloads.showDefaultFolder": [],
  "events.Event.addListener": ["callback"],
  "events.Event.addRules": ["eventName", "webViewInstanceId", "rules"],
  "events.Event.getRules": ["eventName", "webViewInstanceId"],
  "events.Event.hasListener": ["callback"],
  "events.Event.hasListeners": [],
  "events.Event.removeListener": ["callback"],
  "events.Event.removeRules": ["eventName", "webViewInstanceId"],
  "extension.getBackgroundPage": [],
  "extension.getExtensionTabs": [],
  "extension.getURL": ["path"],
  "extension.getViews": [],
  "extension.isAllowedFileSchemeAccess": [],
  "extension.isAllowedIncognitoAccess": [],
  "extension.sendRequest": ["request"],
  "extension.setUpdateUrlData": ["data"],
  "i18n.detectLanguage": ["text"],
  "i18n.getAcceptLanguages": [],
  "i18n.getMessage": ["messageName"],
  "i18n.getUILanguage": [],
  "management.createAppShortcut": ["id"],
  "management.generateAppForLink": ["url", "title"],
  "management.get": ["id"],
  "management.getAll": [],
  "management.getPermissionWarningsById": ["id"],
  "management.getPermissionWarningsByManifest": ["manifestStr"],
  "management.getSelf": [],
  "management.installReplacementWebApp": [],
  "management.launchApp": ["id"],
  "management.setEnabled": ["id", "enabled"],
  "management.setLaunchType": ["id", "launchType"],
  "management.uninstall": ["id"],
  "management.uninstallSelf": [],
  "notifications.clear": ["notificationId"],
  "notifications.create": ["options"],
  "notifications.getAll": [],
  "notifications.getPermissionLevel": [],
  "notifications.update": ["notificationId", "options"],
  "permissions.addHostAccessRequest": ["request"],
  "permissions.contains": ["permissions"],
  "permissions.getAll": [],
  "permissions.remove": ["permissions"],
  "permissions.removeHostAccessRequest": ["request"],
  "permissions.request": ["permissions"],
  "runtime.connect": [],
  "runtime.connectNative": ["application"],
  "runtime.getBackgroundPage": [],
  "runtime.getContexts": ["filter"],
  "runtime.getManifest": [],
  "runtime.getPackageDirectoryEntry": [],
  "runtime.getPlatformInfo": [],
  "runtime.getURL": ["path"],
  "runtime.getVersion": [],
  "runtime.markListenerRegistrationComplete": [],
  "runtime.openOptionsPage": [],
  "runtime.reload": [],
  "runtime.requestUpdateCheck": [],
  "runtime.restart": [],
  "runtime.restartAfterDelay": ["seconds"],
  "runtime.sendMessage": ["message"],
  "runtime.sendNativeMessage": ["application", "message"],
  "runtime.setUninstallURL": ["url"],
  "scripting.executeScript": ["injection"],
  "scripting.getRegisteredContentScripts": [],
  "scripting.insertCSS": ["injection"],
  "scripting.registerContentScripts": ["scripts"],
  "scripting.removeCSS": ["injection"],
  "scripting.unregisterContentScripts": [],
  "scripting.updateContentScripts": ["scripts"],
  "storage.StorageArea.clear": [],
  "storage.StorageArea.get": [],
  "storage.StorageArea.getBytesInUse": [],
  "storage.StorageArea.getKeys": [],
  "storage.StorageArea.remove": ["keys"],
  "storage.StorageArea.set": ["items"],
  "storage.StorageArea.setAccessLevel": ["accessOptions"],
  "tabs.captureVisibleTab": [],
  "tabs.connect": ["tabId"],
  "tabs.create": ["createProperties"],
  "tabs.createSplit": ["tabIds"],
  "tabs.detectLanguage": [],
  "tabs.discard": [],
  "tabs.duplicate": ["tabId"],
  "tabs.executeScript": ["details"],
  "tabs.get": ["tabId"],
  "tabs.getAllInWindow": [],
  "tabs.getCurrent": [],
  "tabs.getSelected": [],
  "tabs.getZoom": [],
  "tabs.getZoomSettings": [],
  "tabs.goBack": [],
  "tabs.goForward": [],
  "tabs.group": ["options"],
  "tabs.highlight": ["highlightInfo"],
  "tabs.insertCSS": ["details"],
  "tabs.move": ["tabIds", "moveProperties"],
  "tabs.query": ["queryInfo"],
  "tabs.reload": [],
  "tabs.remove": ["tabIds"],
  "tabs.removeCSS": ["details"],
  "tabs.sendMessage": ["tabId", "message"],
  "tabs.sendRequest": ["tabId", "request"],
  "tabs.setZoom": ["zoomFactor"],
  "tabs.setZoomSettings": ["zoomSettings"],
  "tabs.ungroup": ["tabIds"],
  "tabs.unsplit": ["splitViewId"],
  "tabs.update": ["updateProperties"],
  "userScripts.configureWorld": ["properties"],
  "userScripts.execute": ["injection"],
  "userScripts.getScripts": [],
  "userScripts.getWorldConfigurations": [],
  "userScripts.register": ["scripts"],
  "userScripts.resetWorldConfiguration": [],
  "userScripts.unregister": [],
  "userScripts.update": ["scripts"],
  "webNavigation.getAllFrames": ["details"],
  "webNavigation.getFrame": ["details"],
  "webRequest.handlerBehaviorChanged": [],
};

export function isRegisteredApiMethod(fullName: string): boolean {
  return REGISTERED_METHODS.has(fullName);
}

function splitMethod(fullName: string): { namespace: string; method: string } {
  const separator = fullName.indexOf(".");
  if (separator <= 0 || separator === fullName.length - 1) {
    return { namespace: "", method: fullName };
  }
  return {
    namespace: fullName.slice(0, separator),
    method: fullName.slice(separator + 1),
  };
}

function validateArguments(fullName: string, parameters: Readonly<Record<string, unknown>>): ApiError | null {
  for (const name of REQUIRED_PARAMETERS[fullName] ?? []) {
    if (!Object.prototype.hasOwnProperty.call(parameters, name)) {
      return {
        code: "INVALID_ARGUMENTS",
        message: `API method '${fullName}' requires parameter '${name}'`,
      };
    }
  }
  return null;
}

export function callApi(
  dispatcher: ApiDispatcher,
  fullName: string,
  parameters: Readonly<Record<string, unknown>> = {},
): Promise<unknown> {
  if (!isRegisteredApiMethod(fullName)) {
    return Promise.reject({
      code: "API_UNAVAILABLE",
      message: `API method '${fullName}' is not declared by the generated schema`,
    } satisfies ApiError);
  }
  const validation = validateArguments(fullName, parameters);
  if (validation !== null) {
    return Promise.reject(validation);
  }
  const target = splitMethod(fullName);
  return dispatcher
    .dispatch({
      namespace: target.namespace,
      method: target.method,
      fullName,
      parameters,
    })
    .then((outcome) => {
      if (outcome.ok) return outcome.value;
      return Promise.reject(outcome.error);
    })
    .catch((error: unknown) => {
      if (error !== null && typeof error === "object" && "code" in error) {
        return Promise.reject(error);
      }
      return Promise.reject({
        code: "DISPATCH_FAILED",
        message: error instanceof Error ? error.message : String(error),
      } satisfies ApiError);
    });
}

export function callApiWithCallback(
  dispatcher: ApiDispatcher,
  fullName: string,
  parameters: Readonly<Record<string, unknown>>,
  callback: (result: ApiCallbackResult) => void,
): () => void {
  if (!isRegisteredApiMethod(fullName)) {
    callback({
      ok: false,
      error: {
        code: "API_UNAVAILABLE",
        message: `API method '${fullName}' is not declared by the generated schema`,
      },
    });
    return () => {};
  }
  const validation = validateArguments(fullName, parameters);
  if (validation !== null) {
    callback({ ok: false, error: validation });
    return () => {};
  }
  const target = splitMethod(fullName);
  let cancelled = false;
  dispatcher
    .dispatch({
      namespace: target.namespace,
      method: target.method,
      fullName,
      parameters,
    })
    .then((outcome) => {
      if (!cancelled) callback(outcome);
    })
    .catch((error: unknown) => {
      if (!cancelled) {
        callback({
          ok: false,
          error: {
            code: "DISPATCH_FAILED",
            message: error instanceof Error ? error.message : String(error),
          },
        });
      }
    });
  return () => {
    cancelled = true;
  };
}
