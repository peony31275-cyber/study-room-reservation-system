import { lazy, Suspense } from 'react';
import { Route, Routes } from 'react-router';
import { PublicOnly, RequireAdmin, RequireAuth } from './auth/routeGuards';
import { AppLayout } from './components/layout/AppLayout';
import { LoadingState } from './components/ui/feedback';
import { DashboardPage } from './pages/DashboardPage';
import { LoginPage } from './pages/LoginPage';
import { MyReservationsPage } from './pages/MyReservationsPage';
import { NotFoundPage } from './pages/NotFoundPage';
import { ProfilePage } from './pages/ProfilePage';
import { RegisterPage } from './pages/RegisterPage';
import { ReservationDetailsPage } from './pages/ReservationDetailsPage';
import { RoomDetailsPage } from './pages/RoomDetailsPage';
import { RoomsPage } from './pages/RoomsPage';

// The admin area is a chunk of its own, loaded when an administrator first opens it.
const loadAdminArea = () => import('./pages/admin/adminArea');
const AdminLayout = lazy(async () => ({ default: (await loadAdminArea()).AdminLayout }));
const AdminOverviewPage = lazy(async () => ({ default: (await loadAdminArea()).AdminOverviewPage }));
const AdminRoomsPage = lazy(async () => ({ default: (await loadAdminArea()).AdminRoomsPage }));
const AdminRoomCreatePage = lazy(async () => ({ default: (await loadAdminArea()).AdminRoomCreatePage }));
const AdminRoomPage = lazy(async () => ({ default: (await loadAdminArea()).AdminRoomPage }));
const AdminRoomEditPage = lazy(async () => ({ default: (await loadAdminArea()).AdminRoomEditPage }));
const AdminReservationsPage = lazy(async () => ({ default: (await loadAdminArea()).AdminReservationsPage }));
const AdminNotFoundPage = lazy(async () => ({ default: (await loadAdminArea()).AdminNotFoundPage }));

/**
 * The app's pages. Everything but sign-in and registration needs a session; the admin area also needs the
 * server to report the account as an administrator. Only routes the backend's API supports exist: there's
 * no page for one reservation as an administrator, since no admin endpoint returns one.
 */
export function AppRoutes() {
  return (
    <Routes>
      <Route element={<PublicOnly />}>
        <Route path="/login" element={<LoginPage />} />
        <Route path="/register" element={<RegisterPage />} />
      </Route>
      <Route element={<RequireAuth />}>
        <Route element={<AppLayout />}>
          <Route index element={<DashboardPage />} />
          <Route path="rooms" element={<RoomsPage />} />
          <Route path="rooms/:roomId" element={<RoomDetailsPage />} />
          <Route path="reservations" element={<MyReservationsPage />} />
          <Route path="reservations/:reservationId" element={<ReservationDetailsPage />} />
          <Route path="profile" element={<ProfilePage />} />
          <Route path="*" element={<NotFoundPage />} />
        </Route>
        <Route path="admin" element={<RequireAdmin />}>
          <Route
            element={
              <Suspense fallback={<LoadingState label="Loading the admin area…" />}>
                <AdminLayout />
              </Suspense>
            }
          >
            <Route index element={<AdminOverviewPage />} />
            <Route path="rooms" element={<AdminRoomsPage />} />
            <Route path="rooms/new" element={<AdminRoomCreatePage />} />
            <Route path="rooms/:roomId" element={<AdminRoomPage />} />
            <Route path="rooms/:roomId/edit" element={<AdminRoomEditPage />} />
            <Route path="reservations" element={<AdminReservationsPage />} />
            <Route path="*" element={<AdminNotFoundPage />} />
          </Route>
        </Route>
      </Route>
    </Routes>
  );
}
