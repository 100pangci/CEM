/**
 * Generated from Chromium 52bdd21723d5db0c9ab11716d38feac74828cf84 (158.0.8127.42) by tools/generate_schema_inventory.py.
 * These are upstream schema declarations only. CEM does not implement
 * these APIs; schema presence is not implementation.
 */

declare namespace chrome {
  namespace action {
    interface OpenPopupOptions {
      windowId?: number;
    }

    interface TabDetails {
      tabId?: number;
    }

    interface UserSettings {
      isOnToolbar: boolean;
    }

    interface UserSettingsChange {
      isOnToolbar?: boolean;
    }

    interface OnClickedEvent {
      addListener(listener: (tab: chrome.tabs.Tab) => void): void;
      removeListener(listener: (tab: chrome.tabs.Tab) => void): void;
      hasListener(listener: (tab: chrome.tabs.Tab) => void): boolean;
    }
    const onClicked: OnClickedEvent;

    interface OnUserSettingsChangedEvent {
      addListener(listener: (change: UserSettingsChange) => void): void;
      removeListener(listener: (change: UserSettingsChange) => void): void;
      hasListener(listener: (change: UserSettingsChange) => void): boolean;
    }
    const onUserSettingsChanged: OnUserSettingsChangedEvent;

    function disable(tabId: number | undefined): Promise<void>;
    function disable(tabId: number | undefined, callback: () => void): void;
    function enable(tabId: number | undefined): Promise<void>;
    function enable(tabId: number | undefined, callback: () => void): void;
    function getBadgeBackgroundColor(details: TabDetails): Promise<chrome.extensionTypes.ColorArray>;
    function getBadgeBackgroundColor(details: TabDetails, callback: (result: chrome.extensionTypes.ColorArray) => void): void;
    function getBadgeText(details: TabDetails): Promise<string>;
    function getBadgeText(details: TabDetails, callback: (result: string) => void): void;
    function getBadgeTextColor(details: TabDetails): Promise<chrome.extensionTypes.ColorArray>;
    function getBadgeTextColor(details: TabDetails, callback: (result: chrome.extensionTypes.ColorArray) => void): void;
    function getPopup(details: TabDetails): Promise<string>;
    function getPopup(details: TabDetails, callback: (result: string) => void): void;
    function getTitle(details: TabDetails): Promise<string>;
    function getTitle(details: TabDetails, callback: (result: string) => void): void;
    function getUserSettings(): Promise<UserSettings>;
    function getUserSettings(callback: (userSettings: UserSettings) => void): void;
    function isEnabled(tabId: number | undefined): Promise<boolean>;
    function isEnabled(tabId: number | undefined, callback: (isEnabled: boolean) => void): void;
    function openPopup(options: OpenPopupOptions | undefined): Promise<void>;
    function openPopup(options: OpenPopupOptions | undefined, callback: () => void): void;
    function setBadgeBackgroundColor(details: { color: (string | chrome.extensionTypes.ColorArray); tabId?: number }): Promise<void>;
    function setBadgeBackgroundColor(details: { color: (string | chrome.extensionTypes.ColorArray); tabId?: number }, callback: () => void): void;
    function setBadgeText(details: { tabId?: number; text?: string }): Promise<void>;
    function setBadgeText(details: { tabId?: number; text?: string }, callback: () => void): void;
    function setBadgeTextColor(details: { color: (string | chrome.extensionTypes.ColorArray); tabId?: number }): Promise<void>;
    function setBadgeTextColor(details: { color: (string | chrome.extensionTypes.ColorArray); tabId?: number }, callback: () => void): void;
    function setIcon(details: { imageData?: (chrome.extensionTypes.ImageDataType | Record<string, unknown>); path?: (string | Record<string, unknown>); tabId?: number }): Promise<void>;
    function setIcon(details: { imageData?: (chrome.extensionTypes.ImageDataType | Record<string, unknown>); path?: (string | Record<string, unknown>); tabId?: number }, callback: () => void): void;
    function setPopup(details: { popup: string; tabId?: number }): Promise<void>;
    function setPopup(details: { popup: string; tabId?: number }, callback: () => void): void;
    function setTitle(details: { tabId?: number; title: string }): Promise<void>;
    function setTitle(details: { tabId?: number; title: string }, callback: () => void): void;
  }

  namespace alarms {
    interface Alarm {
      name: string;
      scheduledTime: number;
      periodInMinutes?: number;
      persistAcrossSessions: boolean;
    }

    interface AlarmCreateInfo {
      name?: string;
      when?: number;
      delayInMinutes?: number;
      periodInMinutes?: number;
      persistAcrossSessions?: boolean;
    }

    type OnAlarmListener = (alarm: Alarm) => void;

    interface OnAlarmEvent {
      addListener(listener: (alarm: Alarm) => void): void;
      removeListener(listener: (alarm: Alarm) => void): void;
      hasListener(listener: (alarm: Alarm) => void): boolean;
    }
    const onAlarm: OnAlarmEvent;

    function clear(name: string | undefined): Promise<boolean>;
    function clear(name: string | undefined, callback: () => void): void;
    function clearAll(): Promise<(boolean) | null>;
    function clearAll(callback: () => void): void;
    function create(name: string | undefined, alarmInfo: AlarmCreateInfo): Promise<void>;
    function create(name: string | undefined, alarmInfo: AlarmCreateInfo, callback: () => void): void;
    function get(name: string | undefined): Promise<(Alarm) | null>;
    function get(name: string | undefined, callback: () => void): void;
    function getAll(): Promise<Array<Alarm>>;
    function getAll(callback: () => void): void;
  }

  namespace commands {
    interface Command {
      description?: string;
      name?: string;
      shortcut?: string;
    }

    interface OnCommandEvent {
      addListener(listener: (command: string, tab: chrome.tabs.Tab | undefined) => void): void;
      removeListener(listener: (command: string, tab: chrome.tabs.Tab | undefined) => void): void;
      hasListener(listener: (command: string, tab: chrome.tabs.Tab | undefined) => void): boolean;
    }
    const onCommand: OnCommandEvent;

    function getAll(): Promise<Array<Command>>;
    function getAll(callback: (commands: Array<Command>) => void): void;
  }

  namespace contextMenus {
    type ContextType = "all" | "page" | "frame" | "selection" | "link" | "editable" | "image" | "video" | "audio" | "launcher" | "browser_action" | "page_action" | "action" | "tab";

    interface CreateProperties {
      checked?: boolean;
      contexts?: Array<ContextType>;
      documentUrlPatterns?: Array<string>;
      enabled?: boolean;
      id?: string;
      onclick?: (...args: unknown[]) => unknown;
      parentId?: (number | string);
      targetUrlPatterns?: Array<string>;
      title?: string;
      type?: ItemType;
      visible?: boolean;
    }

    type ItemType = "normal" | "checkbox" | "radio" | "separator";

    interface OnClickData {
      checked?: boolean;
      editable: boolean;
      frameId?: number;
      frameUrl?: string;
      linkUrl?: string;
      mediaType?: string;
      menuItemId: (number | string);
      pageUrl?: string;
      parentMenuItemId?: (number | string);
      selectionText?: string;
      srcUrl?: string;
      wasChecked?: boolean;
    }

    interface OnClickedEvent {
      addListener(listener: (info: OnClickData, tab: chrome.tabs.Tab | undefined) => void): void;
      removeListener(listener: (info: OnClickData, tab: chrome.tabs.Tab | undefined) => void): void;
      hasListener(listener: (info: OnClickData, tab: chrome.tabs.Tab | undefined) => void): boolean;
    }
    const onClicked: OnClickedEvent;

    const ACTION_MENU_TOP_LEVEL_LIMIT: number;

    function create(createProperties: CreateProperties): Promise<void>;
    function create(createProperties: CreateProperties, callback: () => void): void;
    function remove(menuItemId: (number | string)): Promise<void>;
    function remove(menuItemId: (number | string), callback: () => void): void;
    function removeAll(): Promise<void>;
    function removeAll(callback: () => void): void;
    function update(id: (number | string), updateProperties: { checked?: boolean; contexts?: Array<ContextType>; documentUrlPatterns?: Array<string>; enabled?: boolean; onclick?: (...args: unknown[]) => unknown; parentId?: (number | string); targetUrlPatterns?: Array<string>; title?: string; type?: ItemType; visible?: boolean }): Promise<void>;
    function update(id: (number | string), updateProperties: { checked?: boolean; contexts?: Array<ContextType>; documentUrlPatterns?: Array<string>; enabled?: boolean; onclick?: (...args: unknown[]) => unknown; parentId?: (number | string); targetUrlPatterns?: Array<string>; title?: string; type?: ItemType; visible?: boolean }, callback: () => void): void;
  }

  namespace cookies {
    interface Cookie {
      domain: string;
      expirationDate?: number;
      hostOnly: boolean;
      httpOnly: boolean;
      name: string;
      partitionKey?: CookiePartitionKey;
      path: string;
      sameSite: SameSiteStatus;
      secure: boolean;
      session: boolean;
      storeId: string;
      value: string;
    }

    interface CookieDetails {
      name: string;
      partitionKey?: CookiePartitionKey;
      storeId?: string;
      url: string;
    }

    interface CookiePartitionKey {
      hasCrossSiteAncestor?: boolean;
      topLevelSite?: string;
    }

    interface CookieStore {
      id: string;
      tabIds: Array<number>;
    }

    interface FrameDetails {
      documentId?: string;
      frameId?: number;
      tabId?: number;
    }

    type OnChangedCause = "evicted" | "expired" | "explicit" | "expired_overwrite" | "overwrite";

    type SameSiteStatus = "no_restriction" | "lax" | "strict" | "unspecified";

    interface OnChangedEvent {
      addListener(listener: (changeInfo: { cause: OnChangedCause; cookie: Cookie; removed: boolean }) => void): void;
      removeListener(listener: (changeInfo: { cause: OnChangedCause; cookie: Cookie; removed: boolean }) => void): void;
      hasListener(listener: (changeInfo: { cause: OnChangedCause; cookie: Cookie; removed: boolean }) => void): boolean;
    }
    const onChanged: OnChangedEvent;

    function get(details: CookieDetails): Promise<Cookie | undefined>;
    function get(details: CookieDetails, callback: (cookie: Cookie | undefined) => void): void;
    function getAll(details: { domain?: string; name?: string; partitionKey?: CookiePartitionKey; path?: string; secure?: boolean; session?: boolean; storeId?: string; url?: string }): Promise<Array<Cookie>>;
    function getAll(details: { domain?: string; name?: string; partitionKey?: CookiePartitionKey; path?: string; secure?: boolean; session?: boolean; storeId?: string; url?: string }, callback: (cookies: Array<Cookie>) => void): void;
    function getAllCookieStores(): Promise<Array<CookieStore>>;
    function getAllCookieStores(callback: (cookieStores: Array<CookieStore>) => void): void;
    function getPartitionKey(details: FrameDetails): Promise<{ partitionKey: CookiePartitionKey }>;
    function getPartitionKey(details: FrameDetails, callback: (details: { partitionKey: CookiePartitionKey }) => void): void;
    function remove(details: CookieDetails): Promise<{ name: string; partitionKey?: CookiePartitionKey; storeId: string; url: string } | undefined>;
    function remove(details: CookieDetails, callback: (details: { name: string; partitionKey?: CookiePartitionKey; storeId: string; url: string } | undefined) => void): void;
    function set(details: { domain?: string; expirationDate?: number; httpOnly?: boolean; name?: string; partitionKey?: CookiePartitionKey; path?: string; sameSite?: SameSiteStatus; secure?: boolean; storeId?: string; url: string; value?: string }): Promise<Cookie | undefined>;
    function set(details: { domain?: string; expirationDate?: number; httpOnly?: boolean; name?: string; partitionKey?: CookiePartitionKey; path?: string; sameSite?: SameSiteStatus; secure?: boolean; storeId?: string; url: string; value?: string }, callback: (cookie: Cookie | undefined) => void): void;
  }

  namespace declarativeNetRequest {
    interface DNRInfo {
      rule_resources: Array<Ruleset>;
    }

    type DomainType = "firstParty" | "thirdParty";

    interface ExtensionActionOptions {
      displayActionCountAsBadgeText?: boolean;
      tabUpdate?: TabActionCountUpdate;
    }

    interface ExtensionManifest {
      declarative_net_request?: DNRInfo;
    }

    type ExtensionTypesDocumentLifecycle = Record<string, unknown>;

    type ExtensionTypesFrameType = Record<string, unknown>;

    interface GetDisabledRuleIdsOptions {
      rulesetId: string;
    }

    interface GetRulesFilter {
      ruleIds?: Array<number>;
    }

    interface HeaderInfo {
      header: string;
      values?: Array<string>;
      excludedValues?: Array<string>;
    }

    type HeaderOperation = "append" | "set" | "remove";

    interface HeaderRegexOptions {
      matchAll?: boolean;
    }

    interface IsRegexSupportedResult {
      isSupported: boolean;
      reason?: UnsupportedRegexReason;
    }

    interface MatchedRule {
      ruleId: number;
      rulesetId: string;
    }

    interface MatchedRuleInfo {
      rule: MatchedRule;
      timeStamp: number;
      tabId: number;
    }

    interface MatchedRuleInfoDebug {
      rule: MatchedRule;
      request: RequestDetails;
    }

    interface MatchedRulesFilter {
      tabId?: number;
      minTimeStamp?: number;
    }

    interface ModifyHeaderInfo {
      header: string;
      operation: HeaderOperation;
      value?: string;
      regexFilter?: string;
      regexSubstitution?: string;
      regexOptions?: HeaderRegexOptions;
    }

    type OnRuleMatchedDebugListener = (info: MatchedRuleInfoDebug) => void;

    interface QueryKeyValue {
      key: string;
      value: string;
      replaceOnly?: boolean;
    }

    interface QueryTransform {
      removeParams?: Array<string>;
      addOrReplaceParams?: Array<QueryKeyValue>;
    }

    interface Redirect {
      extensionPath?: string;
      transform?: URLTransform;
      url?: string;
      regexSubstitution?: string;
    }

    interface RegexOptions {
      regex: string;
      isCaseSensitive?: boolean;
      requireCapturing?: boolean;
    }

    interface RequestDetails {
      requestId: string;
      url: string;
      initiator?: string;
      method: string;
      frameId: number;
      documentId?: string;
      frameType?: ExtensionTypesFrameType;
      documentLifecycle?: ExtensionTypesDocumentLifecycle;
      parentFrameId: number;
      parentDocumentId?: string;
      tabId: number;
      type: ResourceType;
    }

    type RequestMethod = "connect" | "delete" | "get" | "head" | "options" | "patch" | "post" | "put" | "other";

    type ResourceType = "main_frame" | "sub_frame" | "stylesheet" | "script" | "image" | "font" | "object" | "xmlhttprequest" | "ping" | "csp_report" | "media" | "websocket" | "webtransport" | "webbundle" | "other";

    interface Rule {
      id: number;
      priority?: number;
      condition: RuleCondition;
      action: RuleAction;
    }

    interface RuleAction {
      type: RuleActionType;
      redirect?: Redirect;
      requestHeaders?: Array<ModifyHeaderInfo>;
      responseHeaders?: Array<ModifyHeaderInfo>;
    }

    type RuleActionType = "block" | "redirect" | "allow" | "upgradeScheme" | "modifyHeaders" | "allowAllRequests";

    interface RuleCondition {
      urlFilter?: string;
      regexFilter?: string;
      isUrlFilterCaseSensitive?: boolean;
      initiatorDomains?: Array<string>;
      excludedInitiatorDomains?: Array<string>;
      requestDomains?: Array<string>;
      excludedRequestDomains?: Array<string>;
      topDomains?: Array<string>;
      excludedTopDomains?: Array<string>;
      domains?: Array<string>;
      excludedDomains?: Array<string>;
      resourceTypes?: Array<ResourceType>;
      excludedResourceTypes?: Array<ResourceType>;
      requestMethods?: Array<RequestMethod>;
      excludedRequestMethods?: Array<RequestMethod>;
      domainType?: DomainType;
      tabIds?: Array<number>;
      excludedTabIds?: Array<number>;
      responseHeaders?: Array<HeaderInfo>;
      excludedResponseHeaders?: Array<HeaderInfo>;
    }

    type RuleConditionKeys = "urlFilter" | "regexFilter" | "isUrlFilterCaseSensitive" | "initiatorDomains" | "excludedInitiatorDomains" | "requestDomains" | "excludedRequestDomains" | "topDomains" | "excludedTopDomains" | "domains" | "excludedDomains" | "resourceTypes" | "excludedResourceTypes" | "requestMethods" | "excludedRequestMethods" | "domainType" | "tabIds" | "excludedTabIds" | "responseHeaders" | "excludedResponseHeaders";

    interface RulesMatchedDetails {
      rulesMatchedInfo: Array<MatchedRuleInfo>;
    }

    interface Ruleset {
      id: string;
      path: string;
      enabled: boolean;
    }

    interface TabActionCountUpdate {
      tabId: number;
      increment: number;
    }

    interface TestMatchOutcomeResult {
      matchedRules: Array<MatchedRule>;
    }

    interface TestMatchRequestDetails {
      url: string;
      initiator?: string;
      method?: RequestMethod;
      type: ResourceType;
      tabId?: number;
      topUrl?: string;
      responseHeaders?: Record<string, unknown>;
    }

    interface URLTransform {
      scheme?: string;
      host?: string;
      port?: string;
      path?: string;
      query?: string;
      queryTransform?: QueryTransform;
      fragment?: string;
      username?: string;
      password?: string;
    }

    type UnsupportedRegexReason = "syntaxError" | "memoryLimitExceeded";

    interface UpdateRuleOptions {
      removeRuleIds?: Array<number>;
      addRules?: Array<Rule>;
    }

    interface UpdateRulesetOptions {
      disableRulesetIds?: Array<string>;
      enableRulesetIds?: Array<string>;
    }

    interface UpdateStaticRulesOptions {
      rulesetId: string;
      disableRuleIds?: Array<number>;
      enableRuleIds?: Array<number>;
    }

    interface OnRuleMatchedDebugEvent {
      addListener(listener: (info: MatchedRuleInfoDebug) => void): void;
      removeListener(listener: (info: MatchedRuleInfoDebug) => void): void;
      hasListener(listener: (info: MatchedRuleInfoDebug) => void): boolean;
    }
    const onRuleMatchedDebug: OnRuleMatchedDebugEvent;

    function getAvailableStaticRuleCount(): Promise<number>;
    function getAvailableStaticRuleCount(callback: () => void): void;
    function getDisabledRuleIds(options: GetDisabledRuleIdsOptions): Promise<Array<number>>;
    function getDisabledRuleIds(options: GetDisabledRuleIdsOptions, callback: () => void): void;
    function getDynamicRules(filter: GetRulesFilter | undefined): Promise<Array<Rule>>;
    function getDynamicRules(filter: GetRulesFilter | undefined, callback: () => void): void;
    function getEnabledRulesets(): Promise<Array<string>>;
    function getEnabledRulesets(callback: () => void): void;
    function getMatchedRules(filter: MatchedRulesFilter | undefined): Promise<RulesMatchedDetails>;
    function getMatchedRules(filter: MatchedRulesFilter | undefined, callback: () => void): void;
    function getSessionRules(filter: GetRulesFilter | undefined): Promise<Array<Rule>>;
    function getSessionRules(filter: GetRulesFilter | undefined, callback: () => void): void;
    function isRegexSupported(regexOptions: RegexOptions): Promise<IsRegexSupportedResult>;
    function isRegexSupported(regexOptions: RegexOptions, callback: () => void): void;
    function setExtensionActionOptions(options: ExtensionActionOptions): Promise<void>;
    function setExtensionActionOptions(options: ExtensionActionOptions, callback: () => void): void;
    function testMatchOutcome(request: TestMatchRequestDetails): Promise<TestMatchOutcomeResult>;
    function testMatchOutcome(request: TestMatchRequestDetails, callback: () => void): void;
    function updateDynamicRules(options: UpdateRuleOptions): Promise<void>;
    function updateDynamicRules(options: UpdateRuleOptions, callback: () => void): void;
    function updateEnabledRulesets(options: UpdateRulesetOptions): Promise<void>;
    function updateEnabledRulesets(options: UpdateRulesetOptions, callback: () => void): void;
    function updateSessionRules(options: UpdateRuleOptions): Promise<void>;
    function updateSessionRules(options: UpdateRuleOptions, callback: () => void): void;
    function updateStaticRules(options: UpdateStaticRulesOptions): Promise<void>;
    function updateStaticRules(options: UpdateStaticRulesOptions, callback: () => void): void;
  }

  namespace downloads {
    interface BooleanDelta {
      previous?: boolean;
      current?: boolean;
    }

    type DangerType = "file" | "url" | "content" | "uncommon" | "host" | "unwanted" | "safe" | "accepted" | "allowlistedByPolicy" | "asyncScanning" | "asyncLocalPasswordScanning" | "passwordProtected" | "blockedTooLarge" | "sensitiveContentWarning" | "sensitiveContentBlock" | "deepScannedFailed" | "deepScannedSafe" | "deepScannedOpenedDangerous" | "promptForScanning" | "promptForLocalPasswordScanning" | "accountCompromise" | "blockedScanFailed" | "forceSaveToGdrive" | "forceSaveToOnedrive";

    interface DoubleDelta {
      previous?: number;
      current?: number;
    }

    interface DownloadDelta {
      id: number;
      url?: StringDelta;
      finalUrl?: StringDelta;
      filename?: StringDelta;
      danger?: StringDelta;
      mime?: StringDelta;
      startTime?: StringDelta;
      endTime?: StringDelta;
      state?: StringDelta;
      canResume?: BooleanDelta;
      paused?: BooleanDelta;
      error?: StringDelta;
      totalBytes?: DoubleDelta;
      fileSize?: DoubleDelta;
      exists?: BooleanDelta;
    }

    interface DownloadItem {
      id: number;
      url: string;
      finalUrl: string;
      referrer: string;
      filename: string;
      incognito: boolean;
      danger: DangerType;
      mime: string;
      startTime: string;
      endTime?: string;
      estimatedEndTime?: string;
      state: State;
      paused: boolean;
      canResume: boolean;
      error?: InterruptReason;
      bytesReceived: number;
      totalBytes: number;
      fileSize: number;
      exists: boolean;
      byExtensionId?: string;
      byExtensionName?: string;
    }

    interface DownloadOptions {
      url: string;
      filename?: string;
      conflictAction?: FilenameConflictAction;
      saveAs?: boolean;
      method?: HttpMethod;
      headers?: Array<HeaderNameValuePair>;
      body?: string;
    }

    interface DownloadQuery {
      query?: Array<string>;
      startedBefore?: string;
      startedAfter?: string;
      endedBefore?: string;
      endedAfter?: string;
      totalBytesGreater?: number;
      totalBytesLess?: number;
      filenameRegex?: string;
      urlRegex?: string;
      finalUrlRegex?: string;
      limit?: number;
      orderBy?: Array<string>;
      id?: number;
      url?: string;
      finalUrl?: string;
      filename?: string;
      danger?: DangerType;
      mime?: string;
      startTime?: string;
      endTime?: string;
      state?: State;
      paused?: boolean;
      error?: InterruptReason;
      bytesReceived?: number;
      totalBytes?: number;
      fileSize?: number;
      exists?: boolean;
    }

    type FilenameConflictAction = "uniquify" | "overwrite" | "prompt";

    interface FilenameSuggestion {
      filename: string;
      conflictAction?: FilenameConflictAction;
    }

    interface GetFileIconOptions {
      size?: number;
    }

    interface HeaderNameValuePair {
      name: string;
      value: string;
    }

    type HttpMethod = "GET" | "POST";

    type InterruptReason = "FILE_FAILED" | "FILE_ACCESS_DENIED" | "FILE_NO_SPACE" | "FILE_NAME_TOO_LONG" | "FILE_TOO_LARGE" | "FILE_VIRUS_INFECTED" | "FILE_TRANSIENT_ERROR" | "FILE_BLOCKED" | "FILE_SECURITY_CHECK_FAILED" | "FILE_TOO_SHORT" | "FILE_HASH_MISMATCH" | "FILE_SAME_AS_SOURCE" | "NETWORK_FAILED" | "NETWORK_TIMEOUT" | "NETWORK_DISCONNECTED" | "NETWORK_SERVER_DOWN" | "NETWORK_INVALID_REQUEST" | "SERVER_FAILED" | "SERVER_NO_RANGE" | "SERVER_BAD_CONTENT" | "SERVER_UNAUTHORIZED" | "SERVER_CERT_PROBLEM" | "SERVER_FORBIDDEN" | "SERVER_UNREACHABLE" | "SERVER_CONTENT_LENGTH_MISMATCH" | "SERVER_CROSS_ORIGIN_REDIRECT" | "USER_CANCELED" | "USER_SHUTDOWN" | "CRASH";

    type OnChangedListener = (downloadDelta: DownloadDelta) => void;

    type OnCreatedListener = (downloadItem: DownloadItem) => void;

    type OnDeterminingFilenameListener = (downloadItem: DownloadItem, suggest: SuggestFilenameCallback) => void;

    type OnErasedListener = (downloadId: number) => void;

    type State = "in_progress" | "interrupted" | "complete";

    interface StringDelta {
      previous?: string;
      current?: string;
    }

    type SuggestFilenameCallback = (suggestion: FilenameSuggestion) => void;

    interface UiOptions {
      enabled: boolean;
    }

    interface OnChangedEvent {
      addListener(listener: (downloadDelta: DownloadDelta) => void): void;
      removeListener(listener: (downloadDelta: DownloadDelta) => void): void;
      hasListener(listener: (downloadDelta: DownloadDelta) => void): boolean;
    }
    const onChanged: OnChangedEvent;

    interface OnCreatedEvent {
      addListener(listener: (downloadItem: DownloadItem) => void): void;
      removeListener(listener: (downloadItem: DownloadItem) => void): void;
      hasListener(listener: (downloadItem: DownloadItem) => void): boolean;
    }
    const onCreated: OnCreatedEvent;

    interface OnDeterminingFilenameEvent {
      addListener(listener: (downloadItem: DownloadItem, suggest: SuggestFilenameCallback) => void): void;
      removeListener(listener: (downloadItem: DownloadItem, suggest: SuggestFilenameCallback) => void): void;
      hasListener(listener: (downloadItem: DownloadItem, suggest: SuggestFilenameCallback) => void): boolean;
    }
    const onDeterminingFilename: OnDeterminingFilenameEvent;

    interface OnErasedEvent {
      addListener(listener: (downloadId: number) => void): void;
      removeListener(listener: (downloadId: number) => void): void;
      hasListener(listener: (downloadId: number) => void): boolean;
    }
    const onErased: OnErasedEvent;

    function acceptDanger(downloadId: number): Promise<void>;
    function acceptDanger(downloadId: number, callback: () => void): void;
    function cancel(downloadId: number): Promise<void>;
    function cancel(downloadId: number, callback: () => void): void;
    function download(options: DownloadOptions): Promise<number>;
    function download(options: DownloadOptions, callback: () => void): void;
    function erase(query: DownloadQuery): Promise<Array<number>>;
    function erase(query: DownloadQuery, callback: () => void): void;
    function getFileIcon(downloadId: number, options: GetFileIconOptions | undefined): Promise<(string) | null>;
    function getFileIcon(downloadId: number, options: GetFileIconOptions | undefined, callback: () => void): void;
    function open(downloadId: number): Promise<void>;
    function open(downloadId: number, callback: () => void): void;
    function pause(downloadId: number): Promise<void>;
    function pause(downloadId: number, callback: () => void): void;
    function removeFile(downloadId: number): Promise<void>;
    function removeFile(downloadId: number, callback: () => void): void;
    function resume(downloadId: number): Promise<void>;
    function resume(downloadId: number, callback: () => void): void;
    function search(query: DownloadQuery): Promise<Array<DownloadItem>>;
    function search(query: DownloadQuery, callback: () => void): void;
    function setShelfEnabled(enabled: boolean): void;
    function setUiOptions(options: UiOptions): Promise<void>;
    function setUiOptions(options: UiOptions, callback: () => void): void;
    function show(downloadId: number): void;
    function showDefaultFolder(): void;
  }

  namespace events {
    interface Event {
      addListener(callback: (...args: unknown[]) => unknown): void;
      addRules(eventName: string, webViewInstanceId: number, rules: Array<Rule>): Promise<Array<Rule>>;
      addRules(eventName: string, webViewInstanceId: number, rules: Array<Rule>, callback: (rules: Array<Rule>) => void): void;
      getRules(eventName: string, webViewInstanceId: number, ruleIdentifiers: Array<string> | undefined): Promise<Array<Rule>>;
      getRules(eventName: string, webViewInstanceId: number, ruleIdentifiers: Array<string> | undefined, callback: (rules: Array<Rule>) => void): void;
      hasListener(callback: (...args: unknown[]) => unknown): boolean;
      hasListeners(): boolean;
      removeListener(callback: (...args: unknown[]) => unknown): void;
      removeRules(eventName: string, webViewInstanceId: number, ruleIdentifiers: Array<string> | undefined): Promise<void>;
      removeRules(eventName: string, webViewInstanceId: number, ruleIdentifiers: Array<string> | undefined, callback: () => void): void;
    }

    interface Rule {
      actions: Array<unknown>;
      conditions: Array<unknown>;
      id?: string;
      priority?: number;
      tags?: Array<string>;
    }

    interface UrlFilter {
      cidrBlocks?: Array<string>;
      hostContains?: string;
      hostEquals?: string;
      hostPrefix?: string;
      hostSuffix?: string;
      originAndPathMatches?: string;
      pathContains?: string;
      pathEquals?: string;
      pathPrefix?: string;
      pathSuffix?: string;
      ports?: Array<(number | Array<number>)>;
      queryContains?: string;
      queryEquals?: string;
      queryPrefix?: string;
      querySuffix?: string;
      schemes?: Array<string>;
      urlContains?: string;
      urlEquals?: string;
      urlMatches?: string;
      urlPrefix?: string;
      urlSuffix?: string;
    }

  }

  namespace extension {
    type ViewType = "tab" | "popup";

    interface OnRequestEvent {
      addListener(listener: (request: unknown | undefined, sender: chrome.runtime.MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      removeListener(listener: (request: unknown | undefined, sender: chrome.runtime.MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      hasListener(listener: (request: unknown | undefined, sender: chrome.runtime.MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): boolean;
    }
    const onRequest: OnRequestEvent;

    interface OnRequestExternalEvent {
      addListener(listener: (request: unknown | undefined, sender: chrome.runtime.MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      removeListener(listener: (request: unknown | undefined, sender: chrome.runtime.MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      hasListener(listener: (request: unknown | undefined, sender: chrome.runtime.MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): boolean;
    }
    const onRequestExternal: OnRequestExternalEvent;

    const inIncognitoContext: boolean;
    const lastError: { message: string };

    function getBackgroundPage(): Record<string, unknown>;
    function getExtensionTabs(windowId: number | undefined): Array<Record<string, unknown>>;
    function getURL(path: string): string;
    function getViews(fetchProperties: { tabId?: number; type?: ViewType; windowId?: number } | undefined): Array<Record<string, unknown>>;
    function isAllowedFileSchemeAccess(): Promise<boolean>;
    function isAllowedFileSchemeAccess(callback: (isAllowedAccess: boolean) => void): void;
    function isAllowedIncognitoAccess(): Promise<boolean>;
    function isAllowedIncognitoAccess(callback: (isAllowedAccess: boolean) => void): void;
    function sendRequest(extensionId: string | undefined, request: unknown): Promise<unknown>;
    function sendRequest(extensionId: string | undefined, request: unknown, callback: (response: unknown) => void): void;
    function setUpdateUrlData(data: string): void;
  }

  namespace extensionTypes {
    type CSSOrigin = "author" | "user";

    type ColorArray = Array<number>;

    interface DeleteInjectionDetails {
      allFrames?: boolean;
      code?: string;
      cssOrigin?: CSSOrigin;
      file?: string;
      frameId?: number;
      matchAboutBlank?: boolean;
    }

    type DocumentLifecycle = "prerender" | "active" | "cached" | "pending_deletion";

    type ExecutionWorld = "ISOLATED" | "MAIN" | "USER_SCRIPT";

    type FrameType = "outermost_frame" | "fenced_frame" | "sub_frame";

    type ImageDataType = Record<string, unknown>;

    interface ImageDetails {
      format?: ImageFormat;
      quality?: number;
      rect?: Rect;
      scale?: number;
    }

    type ImageFormat = "jpeg" | "png";

    interface InjectDetails {
      allFrames?: boolean;
      code?: string;
      cssOrigin?: CSSOrigin;
      file?: string;
      frameId?: number;
      matchAboutBlank?: boolean;
      runAt?: RunAt;
    }

    interface Rect {
      height: number;
      width: number;
      x: number;
      y: number;
    }

    type RunAt = "document_start" | "document_end" | "document_idle";

  }

  namespace i18n {
    type LanguageCode = string;

    function detectLanguage(text: string): Promise<{ isReliable: boolean; languages: Array<{ language: LanguageCode; percentage: number }> }>;
    function detectLanguage(text: string, callback: (result: { isReliable: boolean; languages: Array<{ language: LanguageCode; percentage: number }> }) => void): void;
    function getAcceptLanguages(): Promise<Array<LanguageCode>>;
    function getAcceptLanguages(callback: (languages: Array<LanguageCode>) => void): void;
    function getMessage(messageName: string, substitutions: unknown | undefined, options: { escapeLt?: boolean } | undefined): string;
    function getUILanguage(): string;
  }

  namespace management {
    type ExtensionDisabledReason = "unknown" | "permissions_increase";

    interface ExtensionInfo {
      appLaunchUrl?: string;
      availableLaunchTypes?: Array<LaunchType>;
      description: string;
      disabledReason?: ExtensionDisabledReason;
      enabled: boolean;
      homepageUrl?: string;
      hostPermissions: Array<string>;
      icons?: Array<IconInfo>;
      id: string;
      installType: ExtensionInstallType;
      isApp: boolean;
      launchType?: LaunchType;
      mayDisable: boolean;
      mayEnable?: boolean;
      name: string;
      offlineEnabled: boolean;
      optionsUrl: string;
      permissions: Array<string>;
      shortName: string;
      type: ExtensionType;
      updateUrl?: string;
      version: string;
      versionName?: string;
    }

    type ExtensionInstallType = "admin" | "development" | "normal" | "sideload" | "other";

    type ExtensionType = "extension" | "hosted_app" | "packaged_app" | "legacy_packaged_app" | "theme" | "login_screen_extension";

    interface IconInfo {
      size: number;
      url: string;
    }

    type LaunchType = "OPEN_AS_REGULAR_TAB" | "OPEN_AS_PINNED_TAB" | "OPEN_AS_WINDOW" | "OPEN_FULL_SCREEN";

    interface UninstallOptions {
      showConfirmDialog?: boolean;
    }

    interface OnDisabledEvent {
      addListener(listener: (info: ExtensionInfo) => void): void;
      removeListener(listener: (info: ExtensionInfo) => void): void;
      hasListener(listener: (info: ExtensionInfo) => void): boolean;
    }
    const onDisabled: OnDisabledEvent;

    interface OnEnabledEvent {
      addListener(listener: (info: ExtensionInfo) => void): void;
      removeListener(listener: (info: ExtensionInfo) => void): void;
      hasListener(listener: (info: ExtensionInfo) => void): boolean;
    }
    const onEnabled: OnEnabledEvent;

    interface OnInstalledEvent {
      addListener(listener: (info: ExtensionInfo) => void): void;
      removeListener(listener: (info: ExtensionInfo) => void): void;
      hasListener(listener: (info: ExtensionInfo) => void): boolean;
    }
    const onInstalled: OnInstalledEvent;

    interface OnUninstalledEvent {
      addListener(listener: (id: string) => void): void;
      removeListener(listener: (id: string) => void): void;
      hasListener(listener: (id: string) => void): boolean;
    }
    const onUninstalled: OnUninstalledEvent;

    function createAppShortcut(id: string): Promise<void>;
    function createAppShortcut(id: string, callback: () => void): void;
    function generateAppForLink(url: string, title: string): Promise<ExtensionInfo>;
    function generateAppForLink(url: string, title: string, callback: (result: ExtensionInfo) => void): void;
    function get(id: string): Promise<ExtensionInfo>;
    function get(id: string, callback: (result: ExtensionInfo) => void): void;
    function getAll(): Promise<Array<ExtensionInfo>>;
    function getAll(callback: (result: Array<ExtensionInfo>) => void): void;
    function getPermissionWarningsById(id: string): Promise<Array<string>>;
    function getPermissionWarningsById(id: string, callback: (permissionWarnings: Array<string>) => void): void;
    function getPermissionWarningsByManifest(manifestStr: string): Promise<Array<string>>;
    function getPermissionWarningsByManifest(manifestStr: string, callback: (permissionWarnings: Array<string>) => void): void;
    function getSelf(): Promise<ExtensionInfo>;
    function getSelf(callback: (result: ExtensionInfo) => void): void;
    function installReplacementWebApp(): Promise<void>;
    function installReplacementWebApp(callback: () => void): void;
    function launchApp(id: string): Promise<void>;
    function launchApp(id: string, callback: () => void): void;
    function setEnabled(id: string, enabled: boolean): Promise<void>;
    function setEnabled(id: string, enabled: boolean, callback: () => void): void;
    function setLaunchType(id: string, launchType: LaunchType): Promise<(...args: unknown[]) => unknown>;
    function setLaunchType(id: string, launchType: LaunchType, callback: () => void): void;
    function uninstall(id: string, options: UninstallOptions | undefined): Promise<void>;
    function uninstall(id: string, options: UninstallOptions | undefined, callback: () => void): void;
    function uninstallSelf(options: UninstallOptions | undefined): Promise<void>;
    function uninstallSelf(options: UninstallOptions | undefined, callback: () => void): void;
  }

  namespace notifications {
    interface NotificationBitmap {
      width: number;
      height: number;
      data?: ArrayBuffer;
    }

    interface NotificationButton {
      title: string;
      iconUrl?: string;
      iconBitmap?: NotificationBitmap;
    }

    interface NotificationItem {
      title: string;
      message: string;
    }

    interface NotificationOptions {
      type?: TemplateType;
      iconUrl?: string;
      iconBitmap?: NotificationBitmap;
      appIconMaskUrl?: string;
      appIconMaskBitmap?: NotificationBitmap;
      title?: string;
      message?: string;
      contextMessage?: string;
      priority?: number;
      eventTime?: number;
      buttons?: Array<NotificationButton>;
      expandedMessage?: string;
      imageUrl?: string;
      imageBitmap?: NotificationBitmap;
      items?: Array<NotificationItem>;
      progress?: number;
      isClickable?: boolean;
      requireInteraction?: boolean;
      silent?: boolean;
    }

    type OnButtonClickedListener = (notificationId: string, buttonIndex: number) => void;

    type OnClickedListener = (notificationId: string) => void;

    type OnClosedListener = (notificationId: string, byUser: boolean) => void;

    type OnPermissionLevelChangedListener = (level: PermissionLevel) => void;

    type OnShowSettingsListener = () => void;

    type PermissionLevel = "granted" | "denied";

    type TemplateType = "basic" | "image" | "list" | "progress";

    interface OnButtonClickedEvent {
      addListener(listener: (notificationId: string, buttonIndex: number) => void): void;
      removeListener(listener: (notificationId: string, buttonIndex: number) => void): void;
      hasListener(listener: (notificationId: string, buttonIndex: number) => void): boolean;
    }
    const onButtonClicked: OnButtonClickedEvent;

    interface OnClickedEvent {
      addListener(listener: (notificationId: string) => void): void;
      removeListener(listener: (notificationId: string) => void): void;
      hasListener(listener: (notificationId: string) => void): boolean;
    }
    const onClicked: OnClickedEvent;

    interface OnClosedEvent {
      addListener(listener: (notificationId: string, byUser: boolean) => void): void;
      removeListener(listener: (notificationId: string, byUser: boolean) => void): void;
      hasListener(listener: (notificationId: string, byUser: boolean) => void): boolean;
    }
    const onClosed: OnClosedEvent;

    interface OnPermissionLevelChangedEvent {
      addListener(listener: (level: PermissionLevel) => void): void;
      removeListener(listener: (level: PermissionLevel) => void): void;
      hasListener(listener: (level: PermissionLevel) => void): boolean;
    }
    const onPermissionLevelChanged: OnPermissionLevelChangedEvent;

    interface OnShowSettingsEvent {
      addListener(listener: () => void): void;
      removeListener(listener: () => void): void;
      hasListener(listener: () => void): boolean;
    }
    const onShowSettings: OnShowSettingsEvent;

    function clear(notificationId: string): Promise<boolean>;
    function clear(notificationId: string, callback: () => void): void;
    function create(notificationId: string | undefined, options: NotificationOptions): Promise<string>;
    function create(notificationId: string | undefined, options: NotificationOptions, callback: () => void): void;
    function getAll(): Promise<Record<string, unknown>>;
    function getAll(callback: () => void): void;
    function getPermissionLevel(): Promise<PermissionLevel>;
    function getPermissionLevel(callback: () => void): void;
    function update(notificationId: string, options: NotificationOptions): Promise<boolean>;
    function update(notificationId: string, options: NotificationOptions, callback: () => void): void;
  }

  namespace permissions {
    interface Permissions {
      origins?: Array<string>;
      permissions?: Array<string>;
    }

    interface OnAddedEvent {
      addListener(listener: (permissions: Permissions) => void): void;
      removeListener(listener: (permissions: Permissions) => void): void;
      hasListener(listener: (permissions: Permissions) => void): boolean;
    }
    const onAdded: OnAddedEvent;

    interface OnRemovedEvent {
      addListener(listener: (permissions: Permissions) => void): void;
      removeListener(listener: (permissions: Permissions) => void): void;
      hasListener(listener: (permissions: Permissions) => void): boolean;
    }
    const onRemoved: OnRemovedEvent;

    function addHostAccessRequest(request: { documentId?: string; pattern?: string; tabId?: number }): Promise<void>;
    function addHostAccessRequest(request: { documentId?: string; pattern?: string; tabId?: number }, callback: () => void): void;
    function contains(permissions: Permissions): Promise<boolean>;
    function contains(permissions: Permissions, callback: (result: boolean) => void): void;
    function getAll(): Promise<Permissions>;
    function getAll(callback: (permissions: Permissions) => void): void;
    function remove(permissions: Permissions): Promise<boolean>;
    function remove(permissions: Permissions, callback: (removed: boolean) => void): void;
    function removeHostAccessRequest(request: { documentId?: string; pattern?: string; tabId?: number }): Promise<void>;
    function removeHostAccessRequest(request: { documentId?: string; pattern?: string; tabId?: number }, callback: () => void): void;
    function request(permissions: Permissions): Promise<boolean>;
    function request(permissions: Permissions, callback: (granted: boolean) => void): void;
  }

  namespace runtime {
    interface ContextFilter {
      contextIds?: Array<string>;
      contextTypes?: Array<ContextType>;
      documentIds?: Array<string>;
      documentOrigins?: Array<string>;
      documentUrls?: Array<string>;
      frameIds?: Array<number>;
      incognito?: boolean;
      tabIds?: Array<number>;
      windowIds?: Array<number>;
    }

    type ContextType = "TAB" | "POPUP" | "BACKGROUND" | "OFFSCREEN_DOCUMENT" | "SIDE_PANEL" | "DEVELOPER_TOOLS";

    interface ExtensionContext {
      contextId: string;
      contextType: ContextType;
      documentId?: string;
      documentOrigin?: string;
      documentUrl?: string;
      frameId: number;
      incognito: boolean;
      tabId: number;
      windowId: number;
    }

    interface ExtensionLoadDetails {
      previousVersion?: string;
      reason: OnLoadedReason;
    }

    interface MessageSender {
      documentId?: string;
      documentLifecycle?: string;
      frameId?: number;
      guestProcessId?: number;
      guestRenderFrameRoutingId?: number;
      id?: string;
      nativeApplication?: string;
      origin?: string;
      tab?: chrome.tabs.Tab;
      tlsChannelId?: string;
      url?: string;
    }

    interface NativeMessageTarget {
      androidCertificates?: Array<string>;
      application: string;
    }

    type OnInstalledReason = "install" | "update" | "chrome_update" | "shared_module_update";

    type OnLoadedReason = "install" | "update" | "browser_update" | "enable" | "startup" | "reload";

    type OnRestartRequiredReason = "app_update" | "os_update" | "periodic";

    type PlatformArch = "arm" | "arm64" | "x86-32" | "x86-64" | "mips" | "mips64" | "riscv64";

    interface PlatformInfo {
      arch: PlatformArch;
      nacl_arch?: PlatformNaclArch;
      os: PlatformOs;
    }

    type PlatformNaclArch = "arm" | "x86-32" | "x86-64" | "mips" | "mips64";

    type PlatformOs = "mac" | "win" | "android" | "cros" | "linux" | "openbsd";

    interface Port {
      disconnect: (...args: unknown[]) => unknown;
      name: string;
      postMessage: (...args: unknown[]) => unknown;
      sender?: MessageSender;
    }

    type RequestUpdateCheckStatus = "throttled" | "no_update" | "update_available";

    interface OnBrowserUpdateAvailableEvent {
      addListener(listener: () => void): void;
      removeListener(listener: () => void): void;
      hasListener(listener: () => void): boolean;
    }
    const onBrowserUpdateAvailable: OnBrowserUpdateAvailableEvent;

    interface OnConnectEvent {
      addListener(listener: (port: Port) => void): void;
      removeListener(listener: (port: Port) => void): void;
      hasListener(listener: (port: Port) => void): boolean;
    }
    const onConnect: OnConnectEvent;

    interface OnConnectExternalEvent {
      addListener(listener: (port: Port) => void): void;
      removeListener(listener: (port: Port) => void): void;
      hasListener(listener: (port: Port) => void): boolean;
    }
    const onConnectExternal: OnConnectExternalEvent;

    interface OnConnectNativeEvent {
      addListener(listener: (port: Port) => void): void;
      removeListener(listener: (port: Port) => void): void;
      hasListener(listener: (port: Port) => void): boolean;
    }
    const onConnectNative: OnConnectNativeEvent;

    interface OnEnabledEvent {
      addListener(listener: () => void): void;
      removeListener(listener: () => void): void;
      hasListener(listener: () => void): boolean;
    }
    const onEnabled: OnEnabledEvent;

    interface OnExtensionLoadedEvent {
      addListener(listener: (details: ExtensionLoadDetails) => void): void;
      removeListener(listener: (details: ExtensionLoadDetails) => void): void;
      hasListener(listener: (details: ExtensionLoadDetails) => void): boolean;
    }
    const onExtensionLoaded: OnExtensionLoadedEvent;

    interface OnInstalledEvent {
      addListener(listener: (details: { id?: string; previousVersion?: string; reason: OnInstalledReason }) => void): void;
      removeListener(listener: (details: { id?: string; previousVersion?: string; reason: OnInstalledReason }) => void): void;
      hasListener(listener: (details: { id?: string; previousVersion?: string; reason: OnInstalledReason }) => void): boolean;
    }
    const onInstalled: OnInstalledEvent;

    interface OnMessageEvent {
      addListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      removeListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      hasListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): boolean;
    }
    const onMessage: OnMessageEvent;

    interface OnMessageExternalEvent {
      addListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      removeListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      hasListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): boolean;
    }
    const onMessageExternal: OnMessageExternalEvent;

    interface OnRestartRequiredEvent {
      addListener(listener: (reason: OnRestartRequiredReason) => void): void;
      removeListener(listener: (reason: OnRestartRequiredReason) => void): void;
      hasListener(listener: (reason: OnRestartRequiredReason) => void): boolean;
    }
    const onRestartRequired: OnRestartRequiredEvent;

    interface OnStartupEvent {
      addListener(listener: () => void): void;
      removeListener(listener: () => void): void;
      hasListener(listener: () => void): boolean;
    }
    const onStartup: OnStartupEvent;

    interface OnSuspendEvent {
      addListener(listener: () => void): void;
      removeListener(listener: () => void): void;
      hasListener(listener: () => void): boolean;
    }
    const onSuspend: OnSuspendEvent;

    interface OnSuspendCanceledEvent {
      addListener(listener: () => void): void;
      removeListener(listener: () => void): void;
      hasListener(listener: () => void): boolean;
    }
    const onSuspendCanceled: OnSuspendCanceledEvent;

    interface OnUpdateAvailableEvent {
      addListener(listener: (details: { version: string }) => void): void;
      removeListener(listener: (details: { version: string }) => void): void;
      hasListener(listener: (details: { version: string }) => void): boolean;
    }
    const onUpdateAvailable: OnUpdateAvailableEvent;

    interface OnUserScriptConnectEvent {
      addListener(listener: (port: Port) => void): void;
      removeListener(listener: (port: Port) => void): void;
      hasListener(listener: (port: Port) => void): boolean;
    }
    const onUserScriptConnect: OnUserScriptConnectEvent;

    interface OnUserScriptMessageEvent {
      addListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      removeListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): void;
      hasListener(listener: (message: unknown | undefined, sender: MessageSender, sendResponse: (...args: unknown[]) => unknown) => void): boolean;
    }
    const onUserScriptMessage: OnUserScriptMessageEvent;

    const id: string;
    const lastError: { message?: string };

    function connect(extensionId: string | undefined, connectInfo: { includeTlsChannelId?: boolean; name?: string } | undefined): Port;
    function connectNative(application: (string | NativeMessageTarget)): Port;
    function getBackgroundPage(): Promise<Record<string, unknown> | undefined>;
    function getBackgroundPage(callback: (backgroundPage: Record<string, unknown> | undefined) => void): void;
    function getContexts(filter: ContextFilter): Promise<Array<ExtensionContext>>;
    function getContexts(filter: ContextFilter, callback: (contexts: Array<ExtensionContext>) => void): void;
    function getManifest(): Record<string, unknown>;
    function getPackageDirectoryEntry(): Promise<Record<string, unknown>>;
    function getPackageDirectoryEntry(callback: (directoryEntry: Record<string, unknown>) => void): void;
    function getPlatformInfo(): Promise<PlatformInfo>;
    function getPlatformInfo(callback: (platformInfo: PlatformInfo) => void): void;
    function getURL(path: string): string;
    function getVersion(): string;
    function markListenerRegistrationComplete(): Promise<void>;
    function markListenerRegistrationComplete(callback: () => void): void;
    function openOptionsPage(): Promise<void>;
    function openOptionsPage(callback: () => void): void;
    function reload(): void;
    function requestUpdateCheck(): Promise<{ status: RequestUpdateCheckStatus; version?: string }>;
    function requestUpdateCheck(callback: (result: { status: RequestUpdateCheckStatus; version?: string }) => void): void;
    function restart(): void;
    function restartAfterDelay(seconds: number): Promise<void>;
    function restartAfterDelay(seconds: number, callback: () => void): void;
    function sendMessage(extensionId: string | undefined, message: unknown, options: { includeTlsChannelId?: boolean } | undefined): Promise<unknown>;
    function sendMessage(extensionId: string | undefined, message: unknown, options: { includeTlsChannelId?: boolean } | undefined, callback: (response: unknown) => void): void;
    function sendNativeMessage(application: (string | NativeMessageTarget), message: Record<string, unknown>): Promise<unknown>;
    function sendNativeMessage(application: (string | NativeMessageTarget), message: Record<string, unknown>, callback: (response: unknown) => void): void;
    function setUninstallURL(url: string): Promise<void>;
    function setUninstallURL(url: string, callback: () => void): void;
  }

  namespace scripting {
    interface CSSInjection {
      target: InjectionTarget;
      css?: string;
      files?: Array<string>;
      origin?: StyleOrigin;
    }

    interface ContentScriptFilter {
      ids?: Array<string>;
    }

    type ExecutionWorld = "ISOLATED" | "MAIN";

    type ExtensionTypesRunAt = Record<string, unknown>;

    type InjectedFunction = () => void;

    interface InjectionResult {
      result?: unknown;
      frameId: number;
      documentId: string;
    }

    interface InjectionTarget {
      tabId: number;
      frameIds?: Array<number>;
      documentIds?: Array<string>;
      allFrames?: boolean;
    }

    interface RegisteredContentScript {
      id: string;
      matches?: Array<string>;
      excludeMatches?: Array<string>;
      css?: Array<string>;
      js?: Array<string>;
      allFrames?: boolean;
      matchOriginAsFallback?: boolean;
      runAt?: ExtensionTypesRunAt;
      persistAcrossSessions?: boolean;
      world?: ExecutionWorld;
    }

    interface ScriptInjection {
      func?: InjectedFunction;
      args?: Array<unknown>;
      function?: InjectedFunction;
      files?: Array<string>;
      target: InjectionTarget;
      world?: ExecutionWorld;
      injectImmediately?: boolean;
    }

    type StyleOrigin = "AUTHOR" | "USER";

    function executeScript(injection: ScriptInjection): Promise<Array<InjectionResult>>;
    function executeScript(injection: ScriptInjection, callback: () => void): void;
    function getRegisteredContentScripts(filter: ContentScriptFilter | undefined): Promise<Array<RegisteredContentScript>>;
    function getRegisteredContentScripts(filter: ContentScriptFilter | undefined, callback: () => void): void;
    function insertCSS(injection: CSSInjection): Promise<void>;
    function insertCSS(injection: CSSInjection, callback: () => void): void;
    function registerContentScripts(scripts: Array<RegisteredContentScript>): Promise<void>;
    function registerContentScripts(scripts: Array<RegisteredContentScript>, callback: () => void): void;
    function removeCSS(injection: CSSInjection): Promise<void>;
    function removeCSS(injection: CSSInjection, callback: () => void): void;
    function unregisterContentScripts(filter: ContentScriptFilter | undefined): Promise<void>;
    function unregisterContentScripts(filter: ContentScriptFilter | undefined, callback: () => void): void;
    function updateContentScripts(scripts: Array<RegisteredContentScript>): Promise<void>;
    function updateContentScripts(scripts: Array<RegisteredContentScript>, callback: () => void): void;
  }

  namespace storage {
    type AccessLevel = "TRUSTED_CONTEXTS" | "TRUSTED_AND_UNTRUSTED_CONTEXTS";

    interface StorageArea {
      clear(): Promise<void>;
      clear(callback: () => void): void;
      get(keys: (string | Array<string> | Record<string, unknown>) | undefined): Promise<Record<string, unknown>>;
      get(keys: (string | Array<string> | Record<string, unknown>) | undefined, callback: (items: Record<string, unknown>) => void): void;
      getBytesInUse(keys: (string | Array<string>) | undefined): Promise<number>;
      getBytesInUse(keys: (string | Array<string>) | undefined, callback: (bytesInUse: number) => void): void;
      getKeys(): Promise<Array<string>>;
      getKeys(callback: (keys: Array<string>) => void): void;
      remove(keys: (string | Array<string>)): Promise<void>;
      remove(keys: (string | Array<string>), callback: () => void): void;
      set(items: Record<string, unknown>): Promise<void>;
      set(items: Record<string, unknown>, callback: () => void): void;
      setAccessLevel(accessOptions: { accessLevel: AccessLevel }): Promise<void>;
      setAccessLevel(accessOptions: { accessLevel: AccessLevel }, callback: () => void): void;
    }

    interface StorageChange {
      newValue?: unknown;
      oldValue?: unknown;
    }

    interface OnChangedEvent {
      addListener(listener: (changes: Record<string, StorageChange>, areaName: string) => void): void;
      removeListener(listener: (changes: Record<string, StorageChange>, areaName: string) => void): void;
      hasListener(listener: (changes: Record<string, StorageChange>, areaName: string) => void): boolean;
    }
    const onChanged: OnChangedEvent;

    const local: StorageArea;
    const managed: StorageArea;
    const session: StorageArea;
    const sync: StorageArea;

  }

  namespace tabs {
    interface MutedInfo {
      extensionId?: string;
      muted: boolean;
      reason?: MutedInfoReason;
    }

    type MutedInfoReason = "user" | "capture" | "extension";

    interface Tab {
      active: boolean;
      audible?: boolean;
      autoDiscardable: boolean;
      discarded: boolean;
      favIconUrl?: string;
      frozen: boolean;
      groupId: number;
      height?: number;
      highlighted: boolean;
      id?: number;
      incognito: boolean;
      index: number;
      lastAccessed: number;
      mutedInfo?: MutedInfo;
      openerTabId?: number;
      pendingUrl?: string;
      pinned: boolean;
      selected: boolean;
      sessionId?: string;
      splitViewId?: number;
      status?: TabStatus;
      title?: string;
      url?: string;
      width?: number;
      windowId: number;
    }

    type TabStatus = "unloaded" | "loading" | "complete";

    type WindowType = "normal" | "popup" | "panel" | "app" | "devtools" | "custom-tab";

    interface ZoomSettings {
      defaultZoomFactor?: number;
      mode?: ZoomSettingsMode;
      scope?: ZoomSettingsScope;
    }

    type ZoomSettingsMode = "automatic" | "manual" | "disabled";

    type ZoomSettingsScope = "per-origin" | "per-tab";

    interface OnActivatedEvent {
      addListener(listener: (activeInfo: { tabId: number; windowId: number }) => void): void;
      removeListener(listener: (activeInfo: { tabId: number; windowId: number }) => void): void;
      hasListener(listener: (activeInfo: { tabId: number; windowId: number }) => void): boolean;
    }
    const onActivated: OnActivatedEvent;

    interface OnActiveChangedEvent {
      addListener(listener: (tabId: number, selectInfo: { windowId: number }) => void): void;
      removeListener(listener: (tabId: number, selectInfo: { windowId: number }) => void): void;
      hasListener(listener: (tabId: number, selectInfo: { windowId: number }) => void): boolean;
    }
    const onActiveChanged: OnActiveChangedEvent;

    interface OnAttachedEvent {
      addListener(listener: (tabId: number, attachInfo: { newPosition: number; newWindowId: number }) => void): void;
      removeListener(listener: (tabId: number, attachInfo: { newPosition: number; newWindowId: number }) => void): void;
      hasListener(listener: (tabId: number, attachInfo: { newPosition: number; newWindowId: number }) => void): boolean;
    }
    const onAttached: OnAttachedEvent;

    interface OnCreatedEvent {
      addListener(listener: (tab: Tab) => void): void;
      removeListener(listener: (tab: Tab) => void): void;
      hasListener(listener: (tab: Tab) => void): boolean;
    }
    const onCreated: OnCreatedEvent;

    interface OnDetachedEvent {
      addListener(listener: (tabId: number, detachInfo: { oldPosition: number; oldWindowId: number }) => void): void;
      removeListener(listener: (tabId: number, detachInfo: { oldPosition: number; oldWindowId: number }) => void): void;
      hasListener(listener: (tabId: number, detachInfo: { oldPosition: number; oldWindowId: number }) => void): boolean;
    }
    const onDetached: OnDetachedEvent;

    interface OnHighlightChangedEvent {
      addListener(listener: (selectInfo: { tabIds: Array<number>; windowId: number }) => void): void;
      removeListener(listener: (selectInfo: { tabIds: Array<number>; windowId: number }) => void): void;
      hasListener(listener: (selectInfo: { tabIds: Array<number>; windowId: number }) => void): boolean;
    }
    const onHighlightChanged: OnHighlightChangedEvent;

    interface OnHighlightedEvent {
      addListener(listener: (highlightInfo: { tabIds: Array<number>; windowId: number }) => void): void;
      removeListener(listener: (highlightInfo: { tabIds: Array<number>; windowId: number }) => void): void;
      hasListener(listener: (highlightInfo: { tabIds: Array<number>; windowId: number }) => void): boolean;
    }
    const onHighlighted: OnHighlightedEvent;

    interface OnMovedEvent {
      addListener(listener: (tabId: number, moveInfo: { fromIndex: number; toIndex: number; windowId: number }) => void): void;
      removeListener(listener: (tabId: number, moveInfo: { fromIndex: number; toIndex: number; windowId: number }) => void): void;
      hasListener(listener: (tabId: number, moveInfo: { fromIndex: number; toIndex: number; windowId: number }) => void): boolean;
    }
    const onMoved: OnMovedEvent;

    interface OnRemovedEvent {
      addListener(listener: (tabId: number, removeInfo: { isWindowClosing: boolean; windowId: number }) => void): void;
      removeListener(listener: (tabId: number, removeInfo: { isWindowClosing: boolean; windowId: number }) => void): void;
      hasListener(listener: (tabId: number, removeInfo: { isWindowClosing: boolean; windowId: number }) => void): boolean;
    }
    const onRemoved: OnRemovedEvent;

    interface OnReplacedEvent {
      addListener(listener: (addedTabId: number, removedTabId: number) => void): void;
      removeListener(listener: (addedTabId: number, removedTabId: number) => void): void;
      hasListener(listener: (addedTabId: number, removedTabId: number) => void): boolean;
    }
    const onReplaced: OnReplacedEvent;

    interface OnSelectionChangedEvent {
      addListener(listener: (tabId: number, selectInfo: { windowId: number }) => void): void;
      removeListener(listener: (tabId: number, selectInfo: { windowId: number }) => void): void;
      hasListener(listener: (tabId: number, selectInfo: { windowId: number }) => void): boolean;
    }
    const onSelectionChanged: OnSelectionChangedEvent;

    interface OnUpdatedEvent {
      addListener(listener: (tabId: number, changeInfo: { audible?: boolean; autoDiscardable?: boolean; discarded?: boolean; favIconUrl?: string; frozen?: boolean; groupId?: number; mutedInfo?: MutedInfo; pinned?: boolean; splitViewId?: number; status?: TabStatus; title?: string; url?: string }, tab: Tab) => void): void;
      removeListener(listener: (tabId: number, changeInfo: { audible?: boolean; autoDiscardable?: boolean; discarded?: boolean; favIconUrl?: string; frozen?: boolean; groupId?: number; mutedInfo?: MutedInfo; pinned?: boolean; splitViewId?: number; status?: TabStatus; title?: string; url?: string }, tab: Tab) => void): void;
      hasListener(listener: (tabId: number, changeInfo: { audible?: boolean; autoDiscardable?: boolean; discarded?: boolean; favIconUrl?: string; frozen?: boolean; groupId?: number; mutedInfo?: MutedInfo; pinned?: boolean; splitViewId?: number; status?: TabStatus; title?: string; url?: string }, tab: Tab) => void): boolean;
    }
    const onUpdated: OnUpdatedEvent;

    interface OnZoomChangeEvent {
      addListener(listener: (ZoomChangeInfo: { newZoomFactor: number; oldZoomFactor: number; tabId: number; zoomSettings: ZoomSettings }) => void): void;
      removeListener(listener: (ZoomChangeInfo: { newZoomFactor: number; oldZoomFactor: number; tabId: number; zoomSettings: ZoomSettings }) => void): void;
      hasListener(listener: (ZoomChangeInfo: { newZoomFactor: number; oldZoomFactor: number; tabId: number; zoomSettings: ZoomSettings }) => void): boolean;
    }
    const onZoomChange: OnZoomChangeEvent;

    const MAX_CAPTURE_VISIBLE_TAB_CALLS_PER_SECOND: number;
    const SPLIT_VIEW_ID_NONE: number;
    const TAB_ID_NONE: number;
    const TAB_INDEX_NONE: number;

    function captureVisibleTab(windowId: number | undefined, options: chrome.extensionTypes.ImageDetails | undefined): Promise<string>;
    function captureVisibleTab(windowId: number | undefined, options: chrome.extensionTypes.ImageDetails | undefined, callback: (dataUrl: string) => void): void;
    function connect(tabId: number, connectInfo: { documentId?: string; frameId?: number; name?: string } | undefined): chrome.runtime.Port;
    function create(createProperties: { active?: boolean; index?: number; openerTabId?: number; pinned?: boolean; selected?: boolean; splitWithTabId?: number; url?: string; windowId?: number }): Promise<Tab>;
    function create(createProperties: { active?: boolean; index?: number; openerTabId?: number; pinned?: boolean; selected?: boolean; splitWithTabId?: number; url?: string; windowId?: number }, callback: (tab: Tab) => void): void;
    function createSplit(tabIds: Array<number>): Promise<number>;
    function createSplit(tabIds: Array<number>, callback: (splitViewId: number) => void): void;
    function detectLanguage(tabId: number | undefined): Promise<string>;
    function detectLanguage(tabId: number | undefined, callback: (language: string) => void): void;
    function discard(tabId: number | undefined): Promise<Tab | undefined>;
    function discard(tabId: number | undefined, callback: (tab: Tab | undefined) => void): void;
    function duplicate(tabId: number): Promise<Tab | undefined>;
    function duplicate(tabId: number, callback: (tab: Tab | undefined) => void): void;
    function executeScript(tabId: number | undefined, details: chrome.extensionTypes.InjectDetails): Promise<Array<unknown> | undefined>;
    function executeScript(tabId: number | undefined, details: chrome.extensionTypes.InjectDetails, callback: (result: Array<unknown> | undefined) => void): void;
    function get(tabId: number): Promise<Tab>;
    function get(tabId: number, callback: (tab: Tab) => void): void;
    function getAllInWindow(windowId: number | undefined): Promise<Array<Tab>>;
    function getAllInWindow(windowId: number | undefined, callback: (tabs: Array<Tab>) => void): void;
    function getCurrent(): Promise<Tab | undefined>;
    function getCurrent(callback: (tab: Tab | undefined) => void): void;
    function getSelected(windowId: number | undefined): Promise<Tab>;
    function getSelected(windowId: number | undefined, callback: (tab: Tab) => void): void;
    function getZoom(tabId: number | undefined): Promise<number>;
    function getZoom(tabId: number | undefined, callback: (zoomFactor: number) => void): void;
    function getZoomSettings(tabId: number | undefined): Promise<ZoomSettings>;
    function getZoomSettings(tabId: number | undefined, callback: (zoomSettings: ZoomSettings) => void): void;
    function goBack(tabId: number | undefined): Promise<void>;
    function goBack(tabId: number | undefined, callback: () => void): void;
    function goForward(tabId: number | undefined): Promise<void>;
    function goForward(tabId: number | undefined, callback: () => void): void;
    function group(options: { createProperties?: { windowId?: number }; groupId?: number; tabIds: (number | Array<number>) }): Promise<number>;
    function group(options: { createProperties?: { windowId?: number }; groupId?: number; tabIds: (number | Array<number>) }, callback: (groupId: number) => void): void;
    function highlight(highlightInfo: { tabs: (Array<number> | number); windowId?: number }): Promise<unknown>;
    function highlight(highlightInfo: { tabs: (Array<number> | number); windowId?: number }, callback: (window: unknown) => void): void;
    function insertCSS(tabId: number | undefined, details: chrome.extensionTypes.InjectDetails): Promise<void>;
    function insertCSS(tabId: number | undefined, details: chrome.extensionTypes.InjectDetails, callback: () => void): void;
    function move(tabIds: (number | Array<number>), moveProperties: { index: number; windowId?: number }): Promise<(Tab | Array<Tab>)>;
    function move(tabIds: (number | Array<number>), moveProperties: { index: number; windowId?: number }, callback: (tabs: (Tab | Array<Tab>)) => void): void;
    function query(queryInfo: { active?: boolean; audible?: boolean; autoDiscardable?: boolean; currentWindow?: boolean; discarded?: boolean; frozen?: boolean; groupId?: number; highlighted?: boolean; index?: number; lastFocusedWindow?: boolean; muted?: boolean; pinned?: boolean; splitViewId?: number; status?: TabStatus; title?: string; url?: (string | Array<string>); windowId?: number; windowType?: WindowType }): Promise<Array<Tab>>;
    function query(queryInfo: { active?: boolean; audible?: boolean; autoDiscardable?: boolean; currentWindow?: boolean; discarded?: boolean; frozen?: boolean; groupId?: number; highlighted?: boolean; index?: number; lastFocusedWindow?: boolean; muted?: boolean; pinned?: boolean; splitViewId?: number; status?: TabStatus; title?: string; url?: (string | Array<string>); windowId?: number; windowType?: WindowType }, callback: (result: Array<Tab>) => void): void;
    function reload(tabId: number | undefined, reloadProperties: { bypassCache?: boolean } | undefined): Promise<void>;
    function reload(tabId: number | undefined, reloadProperties: { bypassCache?: boolean } | undefined, callback: () => void): void;
    function remove(tabIds: (number | Array<number>)): Promise<void>;
    function remove(tabIds: (number | Array<number>), callback: () => void): void;
    function removeCSS(tabId: number | undefined, details: chrome.extensionTypes.DeleteInjectionDetails): Promise<void>;
    function removeCSS(tabId: number | undefined, details: chrome.extensionTypes.DeleteInjectionDetails, callback: () => void): void;
    function sendMessage(tabId: number, message: unknown, options: { documentId?: string; frameId?: number } | undefined): Promise<unknown>;
    function sendMessage(tabId: number, message: unknown, options: { documentId?: string; frameId?: number } | undefined, callback: (response: unknown) => void): void;
    function sendRequest(tabId: number, request: unknown): Promise<unknown>;
    function sendRequest(tabId: number, request: unknown, callback: (response: unknown) => void): void;
    function setZoom(tabId: number | undefined, zoomFactor: number): Promise<void>;
    function setZoom(tabId: number | undefined, zoomFactor: number, callback: () => void): void;
    function setZoomSettings(tabId: number | undefined, zoomSettings: ZoomSettings): Promise<void>;
    function setZoomSettings(tabId: number | undefined, zoomSettings: ZoomSettings, callback: () => void): void;
    function ungroup(tabIds: (number | Array<number>)): Promise<void>;
    function ungroup(tabIds: (number | Array<number>), callback: () => void): void;
    function unsplit(splitViewId: number): Promise<void>;
    function unsplit(splitViewId: number, callback: () => void): void;
    function update(tabId: number | undefined, updateProperties: { active?: boolean; autoDiscardable?: boolean; highlighted?: boolean; muted?: boolean; openerTabId?: number; pinned?: boolean; selected?: boolean; url?: string }): Promise<Tab | undefined>;
    function update(tabId: number | undefined, updateProperties: { active?: boolean; autoDiscardable?: boolean; highlighted?: boolean; muted?: boolean; openerTabId?: number; pinned?: boolean; selected?: boolean; url?: string }, callback: (tab: Tab | undefined) => void): void;
  }

  namespace userScripts {
    type ExecutionWorld = "MAIN" | "USER_SCRIPT";

    type ExtensionTypesRunAt = Record<string, unknown>;

    interface InjectionResult {
      documentId: string;
      frameId: number;
      result?: unknown;
      error?: string;
    }

    interface InjectionTarget {
      allFrames?: boolean;
      documentIds?: Array<string>;
      frameIds?: Array<number>;
      tabId: number;
    }

    interface RegisteredUserScript {
      allFrames?: boolean;
      excludeMatches?: Array<string>;
      id: string;
      includeGlobs?: Array<string>;
      excludeGlobs?: Array<string>;
      js?: Array<ScriptSource>;
      matches?: Array<string>;
      runAt?: ExtensionTypesRunAt;
      world?: ExecutionWorld;
      worldId?: string;
    }

    interface ScriptSource {
      code?: string;
      file?: string;
    }

    interface UserScriptFilter {
      ids?: Array<string>;
    }

    interface UserScriptInjection {
      injectImmediately?: boolean;
      js: Array<ScriptSource>;
      target: InjectionTarget;
      world?: ExecutionWorld;
      worldId?: string;
    }

    interface WorldProperties {
      worldId?: string;
      csp?: string;
      messaging?: boolean;
    }

    function configureWorld(properties: WorldProperties): Promise<void>;
    function configureWorld(properties: WorldProperties, callback: () => void): void;
    function execute(injection: UserScriptInjection): Promise<Array<InjectionResult>>;
    function execute(injection: UserScriptInjection, callback: () => void): void;
    function getScripts(filter: UserScriptFilter | undefined): Promise<Array<RegisteredUserScript>>;
    function getScripts(filter: UserScriptFilter | undefined, callback: () => void): void;
    function getWorldConfigurations(): Promise<Array<WorldProperties>>;
    function getWorldConfigurations(callback: () => void): void;
    function register(scripts: Array<RegisteredUserScript>): Promise<void>;
    function register(scripts: Array<RegisteredUserScript>, callback: () => void): void;
    function resetWorldConfiguration(worldId: string | undefined): Promise<void>;
    function resetWorldConfiguration(worldId: string | undefined, callback: () => void): void;
    function unregister(filter: UserScriptFilter | undefined): Promise<void>;
    function unregister(filter: UserScriptFilter | undefined, callback: () => void): void;
    function update(scripts: Array<RegisteredUserScript>): Promise<void>;
    function update(scripts: Array<RegisteredUserScript>, callback: () => void): void;
  }

  namespace webNavigation {
    type TransitionQualifier = "client_redirect" | "server_redirect" | "forward_back" | "from_address_bar";

    type TransitionType = "link" | "typed" | "auto_bookmark" | "auto_subframe" | "manual_subframe" | "generated" | "start_page" | "form_submit" | "reload" | "keyword" | "keyword_generated";

    interface OnBeforeNavigateEvent {
      addListener(listener: (details: { documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      removeListener(listener: (details: { documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      hasListener(listener: (details: { documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): boolean;
    }
    const onBeforeNavigate: OnBeforeNavigateEvent;

    interface OnCommittedEvent {
      addListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): void;
      removeListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): void;
      hasListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): boolean;
    }
    const onCommitted: OnCommittedEvent;

    interface OnCompletedEvent {
      addListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      removeListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      hasListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): boolean;
    }
    const onCompleted: OnCompletedEvent;

    interface OnCreatedNavigationTargetEvent {
      addListener(listener: (details: { sourceFrameId: number; sourceProcessId: number; sourceTabId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      removeListener(listener: (details: { sourceFrameId: number; sourceProcessId: number; sourceTabId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      hasListener(listener: (details: { sourceFrameId: number; sourceProcessId: number; sourceTabId: number; tabId: number; timeStamp: number; url: string }) => void): boolean;
    }
    const onCreatedNavigationTarget: OnCreatedNavigationTargetEvent;

    interface OnDOMContentLoadedEvent {
      addListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      removeListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      hasListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): boolean;
    }
    const onDOMContentLoaded: OnDOMContentLoadedEvent;

    interface OnErrorOccurredEvent {
      addListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; error: string; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      removeListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; error: string; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): void;
      hasListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; error: string; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; url: string }) => void): boolean;
    }
    const onErrorOccurred: OnErrorOccurredEvent;

    interface OnHistoryStateUpdatedEvent {
      addListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): void;
      removeListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): void;
      hasListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): boolean;
    }
    const onHistoryStateUpdated: OnHistoryStateUpdatedEvent;

    interface OnReferenceFragmentUpdatedEvent {
      addListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): void;
      removeListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): void;
      hasListener(listener: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; tabId: number; timeStamp: number; transitionQualifiers: Array<TransitionQualifier>; transitionType: TransitionType; url: string }) => void): boolean;
    }
    const onReferenceFragmentUpdated: OnReferenceFragmentUpdatedEvent;

    interface OnTabReplacedEvent {
      addListener(listener: (details: { replacedTabId: number; tabId: number; timeStamp: number }) => void): void;
      removeListener(listener: (details: { replacedTabId: number; tabId: number; timeStamp: number }) => void): void;
      hasListener(listener: (details: { replacedTabId: number; tabId: number; timeStamp: number }) => void): boolean;
    }
    const onTabReplaced: OnTabReplacedEvent;

    function getAllFrames(details: { tabId: number }): Promise<Array<{ documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; errorOccurred: boolean; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; url: string }> | undefined>;
    function getAllFrames(details: { tabId: number }, callback: (details: Array<{ documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; errorOccurred: boolean; frameId: number; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; processId: number; url: string }> | undefined) => void): void;
    function getFrame(details: { documentId?: string; frameId?: number; processId?: number; tabId?: number }): Promise<{ documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; errorOccurred: boolean; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; url: string } | undefined>;
    function getFrame(details: { documentId?: string; frameId?: number; processId?: number; tabId?: number }, callback: (details: { documentId: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; errorOccurred: boolean; frameType: chrome.extensionTypes.FrameType; parentDocumentId?: string; parentFrameId: number; url: string } | undefined) => void): void;
  }

  namespace webRequest {
    interface BlockingResponse {
      authCredentials?: { password: string; username: string };
      cancel?: boolean;
      redirectUrl?: string;
      requestHeaders?: HttpHeaders;
      responseHeaders?: HttpHeaders;
    }

    type FormDataItem = (ArrayBuffer | string);

    type HttpHeaders = Array<{ binaryValue?: Array<number>; name: string; value?: string }>;

    type IgnoredActionType = "redirect" | "request_headers" | "response_headers" | "auth_credentials";

    type OnAuthRequiredOptions = "responseHeaders" | "blocking" | "asyncBlocking" | "extraHeaders";

    type OnBeforeRedirectOptions = "responseHeaders" | "extraHeaders";

    type OnBeforeRequestOptions = "blocking" | "requestBody" | "extraHeaders";

    type OnBeforeSendHeadersOptions = "requestHeaders" | "blocking" | "extraHeaders";

    type OnCompletedOptions = "responseHeaders" | "extraHeaders";

    type OnErrorOccurredOptions = "extraHeaders";

    type OnHeadersReceivedOptions = "blocking" | "responseHeaders" | "extraHeaders" | "securityInfo" | "securityInfoRawDer";

    type OnResponseStartedOptions = "responseHeaders" | "extraHeaders";

    type OnSendHeadersOptions = "requestHeaders" | "extraHeaders";

    interface RequestFilter {
      tabId?: number;
      types?: Array<ResourceType>;
      urls: Array<string>;
      windowId?: number;
    }

    type ResourceType = "main_frame" | "sub_frame" | "stylesheet" | "script" | "image" | "font" | "object" | "xmlhttprequest" | "ping" | "csp_report" | "media" | "websocket" | "webbundle" | "other";

    interface SecurityInfo {
      certificates: Array<{ fingerprint: { sha256: string }; rawDER?: ArrayBuffer }>;
      state: string;
    }

    interface UploadData {
      bytes?: unknown;
      file?: string;
    }

    interface OnActionIgnoredEvent {
      addListener(listener: (details: { action: IgnoredActionType; requestId: string }) => void): void;
      removeListener(listener: (details: { action: IgnoredActionType; requestId: string }) => void): void;
      hasListener(listener: (details: { action: IgnoredActionType; requestId: string }) => void): boolean;
    }
    const onActionIgnored: OnActionIgnoredEvent;

    interface OnAuthRequiredEvent {
      addListener(listener: (details: { challenger: { host: string; port: number }; documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; isProxy: boolean; method: string; parentDocumentId?: string; parentFrameId: number; realm?: string; requestId: string; responseHeaders?: HttpHeaders; scheme: string; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }, asyncCallback: (...args: unknown[]) => unknown | undefined) => void): void;
      removeListener(listener: (details: { challenger: { host: string; port: number }; documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; isProxy: boolean; method: string; parentDocumentId?: string; parentFrameId: number; realm?: string; requestId: string; responseHeaders?: HttpHeaders; scheme: string; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }, asyncCallback: (...args: unknown[]) => unknown | undefined) => void): void;
      hasListener(listener: (details: { challenger: { host: string; port: number }; documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; isProxy: boolean; method: string; parentDocumentId?: string; parentFrameId: number; realm?: string; requestId: string; responseHeaders?: HttpHeaders; scheme: string; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }, asyncCallback: (...args: unknown[]) => unknown | undefined) => void): boolean;
    }
    const onAuthRequired: OnAuthRequiredEvent;

    interface OnBeforeRedirectEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; redirectUrl: string; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; redirectUrl: string; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; redirectUrl: string; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onBeforeRedirect: OnBeforeRedirectEvent;

    interface OnBeforeRequestEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle?: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType?: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestBody?: { error?: string; formData?: Record<string, Array<FormDataItem>>; raw?: Array<UploadData> }; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle?: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType?: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestBody?: { error?: string; formData?: Record<string, Array<FormDataItem>>; raw?: Array<UploadData> }; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle?: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType?: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestBody?: { error?: string; formData?: Record<string, Array<FormDataItem>>; raw?: Array<UploadData> }; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onBeforeRequest: OnBeforeRequestEvent;

    interface OnBeforeSendHeadersEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestHeaders?: HttpHeaders; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestHeaders?: HttpHeaders; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestHeaders?: HttpHeaders; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onBeforeSendHeaders: OnBeforeSendHeadersEvent;

    interface OnCompletedEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onCompleted: OnCompletedEvent;

    interface OnErrorOccurredEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; error: string; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; error: string; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; error: string; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onErrorOccurred: OnErrorOccurredEvent;

    interface OnHeadersReceivedEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; securityInfo?: SecurityInfo; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; securityInfo?: SecurityInfo; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; securityInfo?: SecurityInfo; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onHeadersReceived: OnHeadersReceivedEvent;

    interface OnResponseStartedEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; fromCache: boolean; initiator?: string; ip?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestId: string; responseHeaders?: HttpHeaders; statusCode: number; statusLine: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onResponseStarted: OnResponseStartedEvent;

    interface OnSendHeadersEvent {
      addListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestHeaders?: HttpHeaders; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      removeListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestHeaders?: HttpHeaders; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): void;
      hasListener(listener: (details: { documentId?: string; documentLifecycle: chrome.extensionTypes.DocumentLifecycle; frameId: number; frameType: chrome.extensionTypes.FrameType; initiator?: string; method: string; parentDocumentId?: string; parentFrameId: number; requestHeaders?: HttpHeaders; requestId: string; tabId: number; timeStamp: number; type: ResourceType; url: string }) => void): boolean;
    }
    const onSendHeaders: OnSendHeadersEvent;

    const MAX_HANDLER_BEHAVIOR_CHANGED_CALLS_PER_10_MINUTES: number;

    function handlerBehaviorChanged(): Promise<void>;
    function handlerBehaviorChanged(callback: () => void): void;
  }

}
