import 'package:pigeon/pigeon.dart';

class ControlStatus {
  ControlStatus({
    required this.connected,
    required this.active,
    required this.control,
    this.token,
    this.target,
    this.events,
    this.networkState,
    this.networkUrl,
    this.funnel,
    this.pendingId,
    this.pendingName,
    this.remoteActions,
    this.actionId,
    this.actionSummary,
    this.dnsState,
    this.setupState,
    this.clientName,
    this.canRequestActions,
  });
  bool connected;
  bool active;
  bool control;
  String? token;
  String? target;
  List<String>? events;
  String? networkState;
  String? networkUrl;
  bool? funnel;
  String? pendingId;
  String? pendingName;
  bool? remoteActions;
  String? actionId;
  String? actionSummary;
  String? dnsState;
  String? setupState;
  String? clientName;
  bool? canRequestActions;
}

class AppEntry {
  AppEntry({
    required this.packageName,
    required this.label,
    required this.protectedApp,
    required this.fixed,
  });
  String packageName;
  String label;
  bool protectedApp;
  bool fixed;
}

@HostApi()
abstract class ControlApi {
  ControlStatus getStatus(bool reveal);
  void openAccessibilitySettings();
  @async
  void connectNetwork();
  @async
  void connectFunnel();
  @async
  String issueCode();
  @async
  void approvePairing(String id);
  @async
  void denyPairing(String id);
  @async
  void setRemoteActions(bool enabled);
  @async
  void approveAction(String id);
  @async
  void denyAction(String id);
  @async
  void revokeClient();
  @async
  void checkSetup();
  @async
  void openSetup();
  void openNetworkLogin();
  @async
  void disconnectNetwork();
  @async
  void forgetNetwork();
  @async
  List<AppEntry> listApps();
  @async
  void setProtected(String packageName, bool protect);
  @async
  ControlStatus startSession(String target, bool control);
  @async
  ControlStatus stopSession();
}
