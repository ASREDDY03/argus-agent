"""Tests for the /retrain endpoint (async — returns 202 immediately)."""
import time
import app as ml_app


def test_retrain_returns_202_accepted(client):
    """Endpoint must return 202 and not block."""
    r = client.post('/retrain', json={'job_name': 'empty-job'})
    assert r.status_code == 202


def test_retrain_body_contains_status_and_jobs(client):
    r = client.post('/retrain', json={'job_name': 'empty-job'})
    body = r.get_json()
    assert body['status'] == 'accepted'
    assert 'empty-job' in body['jobs']


def test_retrain_all_jobs_lists_all(client):
    ml_app.save_builds('job-a', [100] * 7, ['SUCCESS'] * 7)
    ml_app.save_builds('job-b', [200] * 7, ['SUCCESS'] * 7)
    r = client.post('/retrain', json={})
    assert r.status_code == 202
    body = r.get_json()
    assert set(body['jobs']) == {'job-a', 'job-b'}


def test_retrain_exception_in_background_is_swallowed(client):
    """Lines 379-380: an exception raised inside the background thread must be
    caught and logged — the endpoint still returns 202 and the process must not crash.
    """
    import time
    from unittest.mock import patch

    with patch.object(ml_app, '_retrain_job', side_effect=RuntimeError('simulated retrain error')):
        r = client.post('/retrain', json={'job_name': 'boom-job'})
        assert r.status_code == 202
        time.sleep(0.15)  # let the daemon thread run inside the patch context


def test_retrain_trains_models_in_background(client):
    """Background thread should train and persist both IF and RF models within a short window."""
    ml_app.save_builds('bg-job', [100, 110, 105, 90, 120, 95, 115], ['SUCCESS'] * 7)
    r = client.post('/retrain', json={'job_name': 'bg-job'})
    assert r.status_code == 202

    # Poll for BOTH models — RF is trained after IF so we wait until both are ready
    deadline = time.time() + 5.0
    while time.time() < deadline:
        if (ml_app.load_if_model('bg-job') is not None
                and ml_app.load_rf_model('bg-job') is not None):
            break
        time.sleep(0.05)

    assert ml_app.load_if_model('bg-job') is not None, "IF model not persisted after background retrain"
    assert ml_app.load_rf_model('bg-job') is not None, "RF model not persisted after background retrain"
