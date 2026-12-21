/* SOHT2 © Licensed under MIT 2025. */
import { type MouseEvent, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import Paper from '@mui/material/Paper';
import IconButton from '@mui/material/IconButton';
import MoreVertIcon from '@mui/icons-material/MoreVert';
import Box from '@mui/material/Box';
import Menu from '@mui/material/Menu';
import MenuItem from '@mui/material/MenuItem';
import ListItemIcon from '@mui/material/ListItemIcon';
import RefreshIcon from '@mui/icons-material/Refresh';
import ToggleOnIcon from '@mui/icons-material/ToggleOn';
import ToggleOffIcon from '@mui/icons-material/ToggleOff';
import LinkOffIcon from '@mui/icons-material/LinkOff';
import {
  DataGrid,
  getGridDateOperators,
  type GridColDef,
  type GridColumnVisibilityModel,
  type GridFilterModel,
  type GridPaginationModel,
  type GridSortModel,
} from '@mui/x-data-grid';
import {
  type ActiveFilter,
  type ActiveFilterInputValue,
  type ActiveRequestParams,
  type ActiveSortColumn,
  type ApiError,
  ConnectionApi,
  isActiveSortColumn,
  normalizeActiveFilter,
  type Soht2Connection,
  type TableSorting,
  toActiveFilterInputValue,
} from '../api/soht2Api';
import {
  getDataGridStyle,
  formatBytes,
  formatDateTime,
  getTransportColumn,
} from '../api/functions';
import { ConnectionChangedEvent, dispatchAppErrorEvent } from '../api/appEvents';
import { useDebounce, useEventListener, useInterval, useWebSocket } from '../hooks';
import HeaderMenuButton from '../controls/HeaderMenuButton';
import ConnectionCloseDialog from './ConnectionCloseDialog';
import { useTheme } from '@mui/material/styles';
import DateTimeGridFilter from '../controls/DateTimeGridFilter';
import { NoRowsOverlay, LoadingOverlay } from '../controls/dataGridOverlays';

type ConnectionVisibilityColumn =
  | 'username'
  | 'clientHost'
  | 'targetHost'
  | 'targetPort'
  | 'transport'
  | 'openedAt'
  | 'bytesRead'
  | 'bytesWritten';
type ConnectionSortColumn = ActiveSortColumn;
export type ConnectionsSorting = TableSorting<ConnectionSortColumn>;

export const DEF_CONN_PG_SZ = 50;
const LIVE_WINDOW_MS = 750;

export type ConnectionVisibility = { [K in ConnectionVisibilityColumn]?: boolean };

export type ConnectionFilter = {
  field: ConnectionSortColumn;
  operator: string;
  value?: ActiveFilterInputValue; // NOSONAR typescript:S4782
};

export type ConnectionPagination = { page: number; pageSize: number };

/** The refresh behavior of the connections table. */
export type RefreshMode = 'manual' | 'automatic' | 'live';

export type ConnectionSettings = {
  sorting: ConnectionsSorting;
  visibility: ConnectionVisibility;
  filters: ConnectionFilter[];
  /** The refresh mode; `automatic` preserves the legacy toggle behavior. */
  refreshMode?: RefreshMode;
  pagination?: ConnectionPagination;
};

/** Normalizes legacy settings (`autoRefresh`) or current settings into a refresh mode. */
function toRefreshMode(settings?: Partial<ConnectionSettings> | null): RefreshMode {
  const mode = settings?.refreshMode;
  return mode || 'manual';
}

function toConnectionFilters(m?: GridFilterModel): ConnectionFilter[] {
  return (m?.items ?? []).flatMap<ConnectionFilter>(({ field, operator, value }) =>
    isActiveSortColumn(field) ? [{ field, operator, value: toActiveFilterInputValue(value) }] : []
  );
}

// The server accepts one criterion; the community grid edits at most one filter item.
function toActiveFilter(filters: ConnectionFilter[]): ActiveFilter | null {
  return normalizeActiveFilter(filters[0]);
}

const sameFilter = (a: ActiveFilter | null, b: ActiveFilter | null) =>
  JSON.stringify(a) === JSON.stringify(b);

export default function ConnectionsTable({
  initSettings,
  onSettingsChange,
}: Readonly<{
  initSettings?: ConnectionSettings;
  onSettingsChange?: (s: ConnectionSettings) => void;
}>) {
  const theme = useTheme();

  const [connections, setConnections] = useState([] as Soht2Connection[]);
  const [rowCount, setRowCount] = useState(0);
  const [loading, setLoading] = useState(false);
  const [menuHeaderAnchor, setMenuHeaderAnchor] = useState<HTMLElement | null>(null);
  const [menuRowAnchor, setMenuRowAnchor] = useState<HTMLElement | null>(null);
  const [selectedConnection, setSelectedConnection] = useState<Soht2Connection | null>(null);
  const [sorting, setSorting] = useState(
    initSettings?.sorting ?? { column: null, direction: null }
  );
  const [visibility, setVisibility] = useState(initSettings?.visibility ?? {});
  const [filters, setFilters] = useState(initSettings?.filters ?? []);
  const [filterModel, setFilterModel] = useState<GridFilterModel>(() => ({
    items: (initSettings?.filters ?? []).map(f => ({ ...f })),
  }));
  const [appliedFilter, setAppliedFilter] = useState(() =>
    toActiveFilter(initSettings?.filters ?? [])
  );
  const [pagination, setPagination] = useState<ConnectionPagination>(() => ({
    page: Math.max(initSettings?.pagination?.page ?? 0, 0),
    pageSize: initSettings?.pagination?.pageSize ?? DEF_CONN_PG_SZ,
  }));

  const [refreshMode, setRefreshMode] = useState<RefreshMode>(() => toRefreshMode(initSettings));
  const [bypassCounter, setBypassCounter] = useState(0);
  const [filtersDirty, setFiltersDirty] = useState(false);

  const [closeConnectionOpen, setCloseConnectionOpen] = useState(false);

  const query = useMemo<ActiveRequestParams>(() => {
    const { column, direction } = sorting;
    return {
      pg: pagination.page,
      sz: pagination.pageSize,
      sort: column && direction ? `${column}:${direction}` : undefined,
      filter: appliedFilter,
    };
  }, [appliedFilter, pagination.page, pagination.pageSize, sorting]);
  const queryRef = useRef(query);

  // Only the latest request (by generation) may update rows, totals, page, loading, or errors.
  const generationRef = useRef(0);
  const inFlightRef = useRef<{ key: string; followUp: boolean } | null>(null);
  const skipKeyRef = useRef<string | null>(null);
  const mountedRef = useRef(false);
  const loadingRef = useRef(false);
  const loadSettledRef = useRef<(() => void) | null>(null);
  const livePendingRef = useRef(false);

  const load = useCallback((q: ActiveRequestParams, followUp: boolean = false) => {
    const key = JSON.stringify(q);
    const inFlight = inFlightRef.current;
    if (inFlight?.key === key) {
      // Identical request already pending: reuse it, but refetch afterward for change events.
      if (followUp) inFlight.followUp = true;
      return;
    }
    // A fetch started now observes every signal received so far, satisfying pending live work.
    livePendingRef.current = false;
    const generation = ++generationRef.current;
    const entry = { key, followUp: false };
    inFlightRef.current = entry;
    setLoading(true);
    loadingRef.current = true;
    const isCurrent = () => mountedRef.current && generation === generationRef.current;
    ConnectionApi.active(q)
      .then(res => {
        if (!isCurrent()) return;
        const page = q.pg ?? 0;
        const totalItems = res?.totalItems ?? 0;
        const totalPages = res?.totalPages ?? 0;
        if (totalPages > 0 && page >= totalPages) {
          // Requested page vanished: fetch the last valid page with the same query instead.
          entry.followUp = false;
          setPagination(p => ({ ...p, page: totalPages - 1 }));
          return;
        }
        if (totalPages === 0 && page > 0) {
          // Nothing matches: show the empty page 0 without fetching it again.
          entry.followUp = false;
          skipKeyRef.current = JSON.stringify({ ...q, pg: 0 });
          setPagination(p => ({ ...p, page: 0 }));
        }
        setConnections(res?.data ?? []);
        setRowCount(totalItems);
      })
      .catch(e => {
        if (isCurrent()) dispatchAppErrorEvent(e as ApiError);
      })
      .finally(() => {
        if (!isCurrent()) return;
        inFlightRef.current = null;
        setLoading(false);
        loadingRef.current = false;
        if (entry.followUp) load(queryRef.current);
        loadSettledRef.current?.();
      });
  }, []);

  useEffect(() => {
    const generation = generationRef;
    const inFlight = inFlightRef;
    mountedRef.current = true;
    return () => {
      // Invalidate pending requests so a remount (e.g. StrictMode) never accepts stale results.
      mountedRef.current = false;
      generation.current++;
      inFlight.current = null;
    };
  }, []);

  useEffect(() => {
    queryRef.current = query;
    const key = JSON.stringify(query);
    if (skipKeyRef.current === key) {
      skipKeyRef.current = null;
      return;
    }
    skipKeyRef.current = null;
    load(query);
  }, [load, query]);

  const refresh = useCallback(() => load(queryRef.current), [load]);
  useEventListener(ConnectionChangedEvent.TYPE, () => load(queryRef.current, true));

  const [setRefresh, cancelRefresh] = useInterval(5000, refresh);

  useEffect(() => {
    if (refreshMode === 'automatic' && !bypassCounter) setRefresh();
    return cancelRefresh;
  }, [refreshMode, setRefresh, cancelRefresh, bypassCounter]);

  // Live refresh: a non-resetting window coalesces WebSocket signals into one pending
  // invalidation, so a sustained signal stream cannot starve reloads. Pending work survives
  // pauses (menus, dirty filters) and in-flight requests, and resumes when they clear, keeping
  // signal-driven request starts at least LIVE_WINDOW_MS apart. Pausing never closes the socket.
  const liveTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const liveLastStartRef = useRef(Number.NEGATIVE_INFINITY);
  const liveEnabledRef = useRef(false);

  const startLiveRefresh = useCallback(() => {
    liveTimerRef.current = null;
    if (!livePendingRef.current || !liveEnabledRef.current || loadingRef.current) return;
    livePendingRef.current = false;
    liveLastStartRef.current = performance.now();
    load(queryRef.current);
  }, [load]);

  const scheduleLiveRefresh = useCallback(
    (delay: number) => {
      if (liveTimerRef.current !== null) return;
      liveTimerRef.current = setTimeout(startLiveRefresh, Math.max(delay, 0));
    },
    [startLiveRefresh]
  );

  const cancelLiveRefresh = useCallback(() => {
    if (liveTimerRef.current !== null) clearTimeout(liveTimerRef.current);
    liveTimerRef.current = null;
    livePendingRef.current = false;
  }, []);

  // Resumes retained work once nothing gates it, honoring the spacing from the last start.
  const resumeLiveRefresh = useCallback(() => {
    if (!livePendingRef.current || !liveEnabledRef.current || loadingRef.current) return;
    scheduleLiveRefresh(liveLastStartRef.current + LIVE_WINDOW_MS - performance.now());
  }, [scheduleLiveRefresh]);

  useEffect(() => {
    loadSettledRef.current = resumeLiveRefresh;
    return () => {
      loadSettledRef.current = null;
    };
  }, [resumeLiveRefresh]);

  useEffect(() => {
    liveEnabledRef.current = refreshMode === 'live' && bypassCounter === 0 && !filtersDirty;
    if (refreshMode === 'live') resumeLiveRefresh();
    else cancelLiveRefresh();
  }, [bypassCounter, cancelLiveRefresh, filtersDirty, refreshMode, resumeLiveRefresh]);

  useEffect(() => cancelLiveRefresh, [cancelLiveRefresh]);

  const handleWsSignal = useCallback(() => {
    if (refreshMode !== 'live') return;
    livePendingRef.current = true;
    scheduleLiveRefresh(LIVE_WINDOW_MS);
  }, [refreshMode, scheduleLiveRefresh]);

  const { state: wsState } = useWebSocket(true, handleWsSignal);

  useEffect(() => {
    if (wsState === 'open') {
      setRefreshMode('live');
    } else if (wsState === 'error') {
      // live is unavailable: fall back to manual refresh
      setRefreshMode('manual');
    }
  }, [wsState]);

  const handleBypassCounterOpen = useCallback(() => setBypassCounter(v => v + 1), []);
  const handleBypassCounterClose = useCallback(
    () => setBypassCounter(v => (v > 0 ? v - 1 : 0)),
    []
  );

  const handleMenuHeaderOpen = useCallback(
    (e: MouseEvent<HTMLElement>) => {
      handleBypassCounterOpen();
      setMenuHeaderAnchor(e.currentTarget);
    },
    [handleBypassCounterOpen]
  );
  const handleMenuHeaderClose = useCallback(() => {
    setMenuHeaderAnchor(null);
    handleBypassCounterClose();
  }, [handleBypassCounterClose]);
  const handleManualRefresh = useCallback(() => {
    handleMenuHeaderClose();
    refresh();
  }, [handleMenuHeaderClose, refresh]);
  const handleToggleAutomaticRefresh = useCallback(() => {
    setRefreshMode(prev => (prev === 'automatic' ? 'manual' : 'automatic'));
    handleMenuHeaderClose();
  }, [handleMenuHeaderClose]);
  const handleToggleLiveRefresh = useCallback(() => {
    setRefreshMode(prev => (prev === 'live' ? 'manual' : 'live'));
    handleMenuHeaderClose();
  }, [handleMenuHeaderClose]);

  const handleMenuRowOpen = useCallback((e: MouseEvent<HTMLElement>, conn: Soht2Connection) => {
    setSelectedConnection(conn);
    setMenuRowAnchor(e.currentTarget);
  }, []);
  const handleMenuRowClose = useCallback(() => setMenuRowAnchor(null), []);
  const handleCloseConnectionOpen = useCallback(() => {
    handleMenuRowClose();
    setCloseConnectionOpen(true);
  }, [handleMenuRowClose]);
  const handleCloseConnectionClose = useCallback(() => setCloseConnectionOpen(false), []);

  useEffect(() => {
    if (onSettingsChange)
      onSettingsChange({ sorting, visibility, filters, refreshMode, pagination });
  }, [refreshMode, filters, onSettingsChange, pagination, sorting, visibility]);

  const sortModel: GridSortModel = useMemo(() => {
    if (!sorting.column || !sorting.direction) return [];
    return [{ field: sorting.column, sort: sorting.direction }];
  }, [sorting]);
  const handleSortModelChange = useCallback((model: GridSortModel) => {
    const m = model?.[0];
    setSorting(
      m && isActiveSortColumn(m.field) && m.sort
        ? { column: m.field, direction: m.sort }
        : { column: null, direction: null }
    );
    setPagination(p => (p.page === 0 ? p : { ...p, page: 0 }));
  }, []);
  const handlePaginationModelChange = useCallback((m: GridPaginationModel) => {
    setPagination(p => {
      if (m.pageSize !== p.pageSize) return { page: 0, pageSize: m.pageSize };
      return m.page === p.page ? p : { ...p, page: m.page };
    });
  }, []);
  const handleColumnVisibilityModelChange = useCallback(
    (m: GridColumnVisibilityModel) => setVisibility(m as ConnectionVisibility),
    []
  );
  const handleFilterModelChange = useCallback((m: GridFilterModel) => {
    setFilterModel(m);
    setFilters(toConnectionFilters(m));
    setFiltersDirty(true);
  }, []);

  // Apply only complete filters, after the same 750 ms debounce History uses.
  const applyFilters = useCallback(() => {
    setFiltersDirty(false);
    const next = toActiveFilter(filters);
    if (sameFilter(appliedFilter, next)) return;
    setAppliedFilter(next);
    setPagination(p => (p.page === 0 ? p : { ...p, page: 0 }));
  }, [appliedFilter, filters]);
  useDebounce(750, applyFilters, [applyFilters]);

  const rows = useMemo(
    () => connections.map(c => ({ ...c, username: c.user?.username ?? '' })),
    [connections]
  );

  // noinspection JSUnusedGlobalSymbols
  const columns: GridColDef[] = useMemo(
    () => [
      {
        field: 'id',
        headerName: 'Connection ID',
        flex: 1.5,
        minWidth: 330,
        hideable: false,
        renderCell: ({ value }) => <pre style={{ margin: 0 }}>{value ?? ''}</pre>,
      },
      { field: 'username', headerName: 'User', flex: 0.7, minWidth: 120 },
      { field: 'clientHost', headerName: 'Client Host', flex: 0.7, minWidth: 120 },
      { field: 'targetHost', headerName: 'Target Host', flex: 0.7, minWidth: 120 },
      {
        field: 'targetPort',
        type: 'number',
        headerName: 'Target Port',
        flex: 0.3,
        minWidth: 100,
        align: 'right',
        valueGetter: Number,
        renderCell: ({ value }) => (value ? value.toString() : ''),
      },
      getTransportColumn(),
      {
        field: 'openedAt',
        type: 'dateTime',
        headerName: 'Opened',
        flex: 0.5,
        minWidth: 150,
        valueGetter: value => new Date(value),
        renderCell: ({ value }) => (value ? formatDateTime(value) : ''),
        filterOperators: getGridDateOperators(true).map(operator => ({
          ...operator,
          InputComponent: operator.InputComponent ? DateTimeGridFilter : undefined,
        })),
      },
      {
        field: 'bytesRead',
        type: 'number',
        headerName: 'Read',
        flex: 0.5,
        minWidth: 120,
        valueGetter: Number,
        renderCell: ({ value }) => formatBytes(value ?? 0),
      },
      {
        field: 'bytesWritten',
        type: 'number',
        headerName: 'Written',
        flex: 0.5,
        minWidth: 120,
        valueGetter: Number,
        renderCell: ({ value }) => formatBytes(value ?? 0),
      },
      {
        field: '__rowActions',
        headerName: 'Row Actions',
        width: 60,
        align: 'right',
        headerAlign: 'right',
        sortable: false,
        filterable: false,
        disableColumnMenu: true,
        hideable: false,
        renderHeader: () => (
          <HeaderMenuButton
            menuHeaderAnchor={menuHeaderAnchor}
            handleMenuHeaderOpen={handleMenuHeaderOpen}
          />
        ),
        renderCell: ({ row }) => (
          <IconButton
            size="small"
            aria-label={`actions-${(row as Soht2Connection).id}`}
            aria-controls={menuRowAnchor ? 'user-row-menu' : undefined}
            aria-haspopup="true"
            onClick={e => handleMenuRowOpen(e, row as Soht2Connection)}>
            <MoreVertIcon />
          </IconButton>
        ),
      },
    ],
    [handleMenuHeaderOpen, handleMenuRowOpen, menuHeaderAnchor, menuRowAnchor]
  );

  const sx = useMemo(() => getDataGridStyle(theme), [theme]);

  return (
    <>
      <Paper sx={{ height: '100%', width: '100%', display: 'flex', flexDirection: 'column' }}>
        <Box sx={{ flex: 1, minHeight: 0 }}>
          <DataGrid
            columns={columns}
            rows={rows}
            getRowId={(row: Soht2Connection) => row.id}
            rowCount={rowCount}
            sortingMode="server"
            filterMode="server"
            paginationMode="server"
            loading={loading}
            sortModel={sortModel}
            filterModel={filterModel}
            paginationModel={pagination}
            onPaginationModelChange={handlePaginationModelChange}
            pageSizeOptions={[20, DEF_CONN_PG_SZ, 100]}
            columnVisibilityModel={visibility}
            onSortModelChange={handleSortModelChange}
            onColumnVisibilityModelChange={handleColumnVisibilityModelChange}
            onFilterModelChange={handleFilterModelChange}
            onMenuOpen={handleBypassCounterOpen}
            onMenuClose={handleBypassCounterClose}
            onPreferencePanelOpen={handleBypassCounterOpen}
            onPreferencePanelClose={handleBypassCounterClose}
            disableRowSelectionOnClick
            slots={{ noRowsOverlay: NoRowsOverlay, loadingOverlay: LoadingOverlay }}
            slotProps={{
              noRowsOverlay: { message: 'No active connections available to display.' },
            }}
            sx={sx}
          />
        </Box>
      </Paper>

      <Menu
        id="connections-header-menu"
        anchorEl={menuHeaderAnchor}
        open={!!menuHeaderAnchor}
        onClose={handleMenuHeaderClose}
        anchorOrigin={{ vertical: 'bottom', horizontal: 'right' }}
        transformOrigin={{ vertical: 'top', horizontal: 'right' }}
        keepMounted>
        <MenuItem onClick={handleManualRefresh}>
          <ListItemIcon>
            <RefreshIcon fontSize="small" />
          </ListItemIcon>
          Refresh
        </MenuItem>
        <MenuItem onClick={handleToggleAutomaticRefresh} disabled={refreshMode === 'live'}>
          <ListItemIcon>
            {refreshMode === 'automatic' ? (
              <ToggleOnIcon fontSize="small" />
            ) : (
              <ToggleOffIcon fontSize="small" />
            )}
          </ListItemIcon>
          {`Automatic Refresh: ${refreshMode === 'automatic' ? 'On' : 'Off'}`}
        </MenuItem>
        <MenuItem onClick={handleToggleLiveRefresh} disabled={wsState !== 'open'}>
          <ListItemIcon>
            {refreshMode === 'live' ? (
              <ToggleOnIcon fontSize="small" />
            ) : (
              <ToggleOffIcon fontSize="small" />
            )}
          </ListItemIcon>
          {`Live Refresh: ${refreshMode === 'live' ? 'On' : 'Off'}`}
        </MenuItem>
      </Menu>

      <Menu
        id="connection-row-menu"
        anchorEl={menuRowAnchor}
        open={!!menuRowAnchor}
        onClose={handleMenuRowClose}
        anchorOrigin={{ vertical: 'bottom', horizontal: 'right' }}
        transformOrigin={{ vertical: 'top', horizontal: 'right' }}
        keepMounted>
        <MenuItem onClick={handleCloseConnectionOpen} disabled={!selectedConnection}>
          <ListItemIcon>
            <LinkOffIcon fontSize="small" />
          </ListItemIcon>
          Close Connection
        </MenuItem>
      </Menu>

      <ConnectionCloseDialog
        open={closeConnectionOpen}
        connectionId={selectedConnection?.id}
        onClose={handleCloseConnectionClose}
      />
    </>
  );
}
