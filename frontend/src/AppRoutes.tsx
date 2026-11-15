import { Route, Routes } from 'react-router';
import { PublicOnly, RequireAuth } from './auth/routeGuards';
import { AppLayout } from './components/layout/AppLayout';
import { DashboardPage } from './pages/DashboardPage';
import { LoginPage } from './pages/LoginPage';
import { MyReservationsPage } from './pages/MyReservationsPage';
import { NotFoundPage } from './pages/NotFoundPage';
import { ProfilePage } from './pages/ProfilePage';
import { RegisterPage } from './pages/RegisterPage';
import { ReservationDetailsPage } from './pages/ReservationDetailsPage';
import { RoomDetailsPage } from './pages/RoomDetailsPage';
import { RoomsPage } from './pages/RoomsPage';

/** The app's pages. Everything but sign-in and registration needs a session. */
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
      </Route>
    </Routes>
  );
}
