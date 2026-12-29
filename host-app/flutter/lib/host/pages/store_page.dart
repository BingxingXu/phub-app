import '../strings.dart';
import '../widgets/app_tile.dart' show MarketIcon;
import '../widgets/host_glass.dart';
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import '../services/business.dart';

class StorePage extends StatefulWidget {
  const StorePage({
    super.key,
    required this.business,
    required this.scope,
    required this.downloads,
    required this.active,
    this.openBundled,
  });
  final Future<void> Function(String id)? openBundled;
  final Business business;
  final String scope;
  final bool downloads;
  final bool Function(String id) active;
  @override
  State<StorePage> createState() => _StorePageState();
}

class _StorePageState extends State<StorePage> {
  final query = TextEditingController();
  List<StoreItem>? rows;
  late bool downloads = widget.downloads;
  String? error, operation;
  int revision = 0;
  String category = 'all';
  bool openingMarket = false;
  bool bundled(StoreItem item) =>
      !downloads && !item.remote && widget.business.supports('bundledMarket');
  bool get busy => openingMarket || operation != null;
  bool get current => mounted && widget.business.scope == widget.scope;
  @override
  void initState() {
    super.initState();
    load();
  }

  @override
  void dispose() {
    query.dispose();
    super.dispose();
  }

  Future<void> load() async {
    if (!current) return;
    final token = ++revision;
    setState(() {
      error = null;
      rows = null;
    });
    try {
      final items = await widget.business.items(
        downloads,
        downloads ? '' : query.text.trim(),
      );
      if (current && token == revision) setState(() => rows = items);
    } catch (e) {
      if (current && token == revision) {
        setState(() => error = businessError(e));
      }
    }
  }

  Future<void> openMarket() async {
    if (!current || busy) return;
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() => openingMarket = true);
    try {
      await widget.business.openNativePage(
        widget.business.supports('webMarket') ? 'market' : 'apps.market',
      );
      if (current) await load();
    } catch (e) {
      if (mounted &&
          current &&
          (e is! PlatformException || e.code != 'cancelled')) {
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
      }
    } finally {
      if (mounted) setState(() => openingMarket = false);
    }
  }

  Future<void> change(StoreItem item) async {
    final removing = downloads;
    if (busy || !current || widget.active(item.target)) return;
    if (removing) {
      final ok = await confirmDownloadRemoval(context, item.title);
      if (ok != true || !current || widget.active(item.target)) return;
    }
    setState(() => operation = item.id);
    try {
      if (!removing && item.ownerOnly) {
        if (widget.business.supports('privateMarket')) {
          final open = widget.openBundled;
          if (!item.available || open == null) {
            throw PlatformException(code: 'unavailable');
          }
          final target = await widget.business.privateTarget(item);
          if (!current || widget.active(target)) return;
          await open(target);
        } else if (!await widget.business.openPrivate(item.id)) {
          throw PlatformException(code: 'unavailable');
        }
        return;
      }
      if (bundled(item)) {
        if (!item.available || widget.openBundled == null) {
          throw PlatformException(code: 'unavailable');
        }
        await widget.openBundled!(item.id);
        return;
      }
      final ok = await widget.business.changeItem(removing, item.id);
      if (!mounted || !current) return;
      if (!ok) throw StateError('not complete');
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(removing ? context.tr('已移除下载') : context.tr('下载完成')),
        ),
      );
      await load();
    } catch (e) {
      if (mounted && current) {
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
      }
    } finally {
      if (mounted) setState(() => operation = null);
    }
  }

  Widget row(StoreItem item, ColorScheme palette) {
    final active = widget.active(item.target);
    final info = downloads
        ? item.bytes < 1048576
              ? '${(item.bytes / 1024).ceil()} KB'
              : '${(item.bytes / 1048576).toStringAsFixed(1)} MB'
        : item.description.trim() == item.title.trim()
        ? ''
        : item.description;
    final label = active
        ? context.tr('运行中')
        : downloads
        ? context.tr('移除')
        : (item.ownerOnly || bundled(item)) && item.available
        ? context.tr('打开')
        : item.installed
        ? context.tr('已下载')
        : item.available
        ? context.tr('下载')
        : context.tr('不可用');
    final disabled =
        busy ||
        active ||
        (!downloads &&
            (!item.available ||
                (!item.ownerOnly &&
                    (bundled(item)
                        ? widget.openBundled == null
                        : item.installed))));
    final icon = ClipRRect(
      borderRadius: BorderRadius.circular(16),
      child: Container(
        height: 54,
        width: 54,
        decoration: const BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [Color(0xffb28aff), Color(0xff5138c2)],
          ),
        ),
        child: MarketIcon(
          item.iconUrl,
          Icon(
            item.kind == 'game'
                ? CupertinoIcons.gamecontroller
                : CupertinoIcons.square_grid_2x2,
            color: Colors.white,
            size: 30,
          ),
        ),
      ),
    );
    final progress = const SizedBox.square(
      dimension: 22,
      child: CircularProgressIndicator(strokeWidth: 2),
    );
    if (downloads) {
      return HostPanel(
        child: ListTile(
          leading: icon,
          title: Text(item.title),
          subtitle: Text(info),
          trailing: operation == item.id
              ? progress
              : active
              ? Text(label)
              : null,
          onLongPress: disabled ? null : () => change(item),
        ),
      );
    }
    return Container(
      padding: const EdgeInsets.all(18),
      decoration: BoxDecoration(
        border: Border.all(color: const Color(0x32ebd8ff)),
        borderRadius: BorderRadius.circular(23),
        gradient: const LinearGradient(
          colors: [Color(0xe0332050), Color(0xe023173e)],
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              icon,
              const SizedBox(width: 14),
              Expanded(
                child: Text(
                  item.title,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(
                    fontSize: 19,
                    fontWeight: FontWeight.w700,
                    color: Colors.white,
                  ),
                ),
              ),
            ],
          ),
          if (info.isNotEmpty || item.reason != null)
            Padding(
              padding: const EdgeInsets.only(top: 12),
              child: Text(
                [info, ?item.reason].where((v) => v.isNotEmpty).join(' · '),
                maxLines: 3,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(height: 1.5, color: Color(0xffddd1ef)),
              ),
            ),
          const SizedBox(height: 8),
          Row(
            children: [
              Expanded(
                child: Text(
                  item.kind == 'game' ? context.tr('小游戏') : context.tr('小程序'),
                  style: const TextStyle(color: Color(0xffcab3e6)),
                ),
              ),
              if (item.ownerOnly)
                Container(
                  margin: const EdgeInsetsDirectional.only(end: 10),
                  padding: const EdgeInsets.symmetric(
                    horizontal: 9,
                    vertical: 4,
                  ),
                  decoration: BoxDecoration(
                    color: const Color(0x32deb2ff),
                    borderRadius: BorderRadius.circular(12),
                  ),
                  child: Text(
                    context.tr('私有'),
                    style: const TextStyle(color: Color(0xffefdfff)),
                  ),
                ),
              if (operation == item.id)
                progress
              else
                TextButton(
                  style: TextButton.styleFrom(
                    foregroundColor: palette.primary,
                    backgroundColor: palette.primary.withValues(alpha: .10),
                    side: BorderSide(
                      color: palette.primary.withValues(alpha: .35),
                    ),
                  ),
                  onPressed: disabled ? null : () => change(item),
                  child: Text(label),
                ),
            ],
          ),
        ],
      ),
    );
  }

  Widget controls() {
    final other = downloads ? context.tr('应用市场') : context.tr('下载管理');
    return Wrap(
      spacing: 8,
      runSpacing: 4,
      children: [
        if (widget.business.supports(downloads ? 'market' : 'downloads'))
          Tooltip(
            message: other,
            excludeFromSemantics: true,
            child: TextButton.icon(
              onPressed: busy
                  ? null
                  : downloads && widget.business.supports('webMarket')
                  ? openMarket
                  : () {
                      FocusManager.instance.primaryFocus?.unfocus();
                      downloads = !downloads;
                      load();
                    },
              icon: Icon(
                downloads ? CupertinoIcons.bag : CupertinoIcons.tray_arrow_down,
              ),
              label: Text(other),
            ),
          ),
        if (downloads &&
            widget.business.signedIn &&
            widget.business.supports('webMarket') &&
            widget.business.supports('market'))
          TextButton.icon(
            onPressed: busy
                ? null
                : () {
                    downloads = false;
                    load();
                  },
            icon: const Icon(CupertinoIcons.lock),
            label: Text(context.tr('私有应用')),
          ),
        if (widget.business.supports('apps.market'))
          TextButton.icon(
            onPressed: busy ? null : openMarket,
            icon: const Icon(CupertinoIcons.compass),
            label: Text(context.tr('浏览完整市场')),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final privateOnly =
        !downloads && widget.downloads && widget.business.supports('webMarket');
    final items = rows
        ?.where(
          (item) =>
              (!privateOnly || item.ownerOnly) &&
              (downloads ||
                  category == 'all' ||
                  (item.kind ?? 'app') == category),
        )
        .toList();
    final theme = Theme.of(context);
    // The market has a dark illustrated backdrop even in light mode.
    final palette = ColorScheme.fromSeed(
      seedColor: theme.colorScheme.primary,
      brightness: Brightness.dark,
      surface: const Color(0xff201539),
    );
    return Theme(
      data: downloads
          ? theme
          : theme.copyWith(
              colorScheme: palette,
              scaffoldBackgroundColor: const Color(0xff140c2c),
              textTheme: theme.textTheme.apply(
                bodyColor: Colors.white,
                displayColor: Colors.white,
              ),
              iconTheme: const IconThemeData(color: Colors.white),
              textButtonTheme: TextButtonThemeData(
                style: TextButton.styleFrom(foregroundColor: palette.primary),
              ),
            ),
      child: Scaffold(
        appBar: HostAppBar(
          title: FittedBox(
            child: Text(
              downloads
                  ? context.tr('下载管理')
                  : context.tr(privateOnly ? '私有应用' : '应用市场'),
            ),
          ),
          actions: [
            IconButton(
              tooltip: context.tr('刷新'),
              onPressed: busy ? null : load,
              icon: const Icon(CupertinoIcons.arrow_clockwise),
            ),
          ],
        ),
        body: Stack(
          fit: StackFit.expand,
          children: [
            if (!downloads)
              Align(
                alignment: Alignment.topCenter,
                child: ShaderMask(
                  blendMode: BlendMode.dstIn,
                  shaderCallback: (bounds) => const LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: [Colors.white, Colors.transparent],
                  ).createShader(bounds),
                  child: Image.asset(
                    'assets/twilight.webp',
                    height: 320,
                    width: double.infinity,
                    fit: BoxFit.cover,
                  ),
                ),
              ),
            SafeArea(
              child: Center(
                child: ConstrainedBox(
                  constraints: profileWidth,
                  child: RefreshIndicator(
                    onRefresh: () async {
                      if (!busy) await load();
                    },
                    child: CustomScrollView(
                      physics: const AlwaysScrollableScrollPhysics(),
                      slivers: [
                        SliverPadding(
                          padding: const EdgeInsets.fromLTRB(18, 20, 18, 12),
                          sliver: SliverToBoxAdapter(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                if (!downloads)
                                  Text(
                                    context.tr(privateOnly ? '私有应用' : '探索市场'),
                                    style: TextStyle(
                                      color: Colors.white,
                                      fontSize: 32,
                                      fontWeight: FontWeight.bold,
                                    ),
                                  ),
                                controls(),
                                if (downloads) Text(context.tr('长按应用可移除下载')),
                                if (!downloads)
                                  SearchBar(
                                    backgroundColor:
                                        const WidgetStatePropertyAll(
                                          Color(0xad271248),
                                        ),
                                    side: const WidgetStatePropertyAll(
                                      BorderSide(color: Color(0x96ecd5ff)),
                                    ),
                                    textStyle: const WidgetStatePropertyAll(
                                      TextStyle(color: Colors.white),
                                    ),
                                    hintStyle: const WidgetStatePropertyAll(
                                      TextStyle(color: Color(0xffe0d1ef)),
                                    ),
                                    controller: query,
                                    hintText: context.tr('搜索应用'),
                                    onSubmitted: busy ? null : (_) => load(),
                                    leading: const Padding(
                                      padding: EdgeInsets.only(left: 12),
                                      child: Icon(CupertinoIcons.search),
                                    ),
                                    trailing: [
                                      IconButton(
                                        tooltip: context.tr('搜索'),
                                        onPressed: busy ? null : load,
                                        icon: const Icon(
                                          CupertinoIcons.arrow_right,
                                        ),
                                      ),
                                    ],
                                    elevation: const WidgetStatePropertyAll(0),
                                  ),
                                if (!downloads)
                                  Padding(
                                    padding: const EdgeInsets.only(top: 12),
                                    child: Wrap(
                                      spacing: 6,
                                      children: [
                                        for (final entry in {
                                          'all': context.tr('全部'),
                                          'app': context.tr('小程序'),
                                          'game': context.tr('小游戏'),
                                        }.entries)
                                          ChoiceChip(
                                            showCheckmark: false,
                                            label: Text(entry.value),
                                            labelStyle: TextStyle(
                                              color: category == entry.key
                                                  ? palette.onPrimary
                                                  : palette.onSurfaceVariant,
                                            ),
                                            side: BorderSide.none,
                                            shape: const StadiumBorder(),
                                            backgroundColor:
                                                palette.surfaceContainerHigh,
                                            selectedColor: palette.primary,
                                            selected: category == entry.key,
                                            onSelected: (_) => setState(
                                              () => category = entry.key,
                                            ),
                                          ),
                                      ],
                                    ),
                                  ),
                              ],
                            ),
                          ),
                        ),
                        if (error != null || items == null || items.isEmpty)
                          SliverFillRemaining(
                            hasScrollBody: false,
                            child: Center(
                              child: error != null
                                  ? TextButton(
                                      onPressed: busy ? null : load,
                                      child: Text(
                                        context.tr('{0}  重试', [
                                          context.tr(error!),
                                        ]),
                                      ),
                                    )
                                  : rows == null
                                  ? const CircularProgressIndicator()
                                  : Text(
                                      downloads
                                          ? context.tr('还没有下载的应用')
                                          : context.tr('没有找到应用'),
                                    ),
                            ),
                          )
                        else
                          SliverPadding(
                            padding: const EdgeInsets.fromLTRB(18, 0, 18, 18),
                            sliver: SliverList.separated(
                              itemCount: items.length,
                              separatorBuilder: (_, _) =>
                                  const SizedBox(height: 12),
                              itemBuilder: (_, index) =>
                                  row(items[index], palette),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
