(function () {
  'use strict';

  var STORAGE_KEY = 'lintaskerja_remembered_email';

  var form = document.getElementById('loginForm');
  var emailInput = document.getElementById('emailInput');
  var passwordInput = document.getElementById('passwordInput');
  var emailError = document.getElementById('emailError');
  var passwordError = document.getElementById('passwordError');
  var formBanner = document.getElementById('formBanner');
  var rememberMe = document.getElementById('rememberMe');
  var togglePassword = document.getElementById('togglePassword');
  var eyeOpen = document.getElementById('eyeOpen');
  var eyeClosed = document.getElementById('eyeClosed');
  var strengthBox = document.getElementById('strengthBox');
  var strengthBar = document.getElementById('strengthBar');
  var passwordHint = document.getElementById('passwordHint');
  var submitBtn = document.getElementById('submitBtn');
  var submitSpinner = document.getElementById('submitSpinner');
  var submitLabel = document.getElementById('submitLabel');
  var forgotBtn = document.getElementById('forgotBtn');
  var registerNoteBtn = document.getElementById('registerNoteBtn');
  var loginView = document.getElementById('loginView');
  var successView = document.getElementById('successView');
  var signedEmail = document.getElementById('signedEmail');
  var rememberStatus = document.getElementById('rememberStatus');
  var logoutBtn = document.getElementById('logoutBtn');

  var touched = { email: false, password: false };

  function isValidEmail(value) {
    if (!value || value.length > 254) return false;
    for (var i = 0; i < value.length; i += 1) {
      if (value.charCodeAt(i) <= 32) return false;
    }
    var parts = value.split('@');
    if (parts.length !== 2) return false;
    var local = parts[0];
    var domain = parts[1];
    if (!local || !domain) return false;
    if (domain.indexOf('.') <= 0 || domain.endsWith('.')) return false;
    if (domain.indexOf('..') !== -1) return false;
    var labels = domain.split('.');
    var tld = labels[labels.length - 1];
    return tld.length >= 2;
  }

  function readSavedEmail() {
    try {
      return window.localStorage.getItem(STORAGE_KEY) || '';
    } catch (err) {
      return '';
    }
  }

  function saveEmail(value) {
    try {
      if (value) {
        window.localStorage.setItem(STORAGE_KEY, value);
      } else {
        window.localStorage.removeItem(STORAGE_KEY);
      }
    } catch (err) {
      // Abaikan jika penyimpanan lokal dibatasi
    }
  }

  function setBanner(type, message) {
    if (!message) {
      formBanner.className = 'banner hidden';
      formBanner.textContent = '';
      return;
    }
    formBanner.className = 'banner banner--' + type;
    formBanner.textContent = message;
  }

  function setFieldError(input, errorEl, message) {
    errorEl.textContent = message;
    input.setAttribute('aria-invalid', message ? 'true' : 'false');
  }

  function validateEmail() {
    var value = emailInput.value.trim();
    if (!value) {
      return 'Email wajib diisi.';
    }
    if (!isValidEmail(value)) {
      return 'Format email tidak valid. Contoh: nama@perusahaan.com';
    }
    return '';
  }

  function validatePassword() {
    var value = passwordInput.value;
    if (!value) {
      return 'Kata sandi wajib diisi.';
    }
    if (value.length < 8) {
      return 'Kata sandi minimal 8 karakter.';
    }
    return '';
  }

  function updatePasswordStrength() {
    var value = passwordInput.value;
    if (!value) {
      strengthBox.classList.add('hidden');
      strengthBar.style.width = '0%';
      passwordHint.textContent = 'Kekuatan: -';
      return;
    }

    var score = 0;
    if (value.length >= 8) score += 1;
    if (/[a-z]/.test(value) && /[A-Z]/.test(value)) score += 1;
    if (/[0-9]/.test(value)) score += 1;
    if (/[^A-Za-z0-9]/.test(value)) score += 1;

    var width = '25%';
    var color = '#dc2626';
    var label = 'Lemah — tambahkan huruf besar, angka, atau simbol';

    if (score === 2) {
      width = '50%';
      color = '#d97706';
      label = 'Cukup — coba kombinasikan angka dan simbol';
    } else if (score === 3) {
      width = '75%';
      color = '#0284c7';
      label = 'Baik — hampir sempurna';
    } else if (score >= 4) {
      width = '100%';
      color = '#059669';
      label = 'Kuat — kombinasi karakter aman';
    }

    strengthBox.classList.remove('hidden');
    strengthBar.style.width = width;
    strengthBar.style.backgroundColor = color;
    passwordHint.textContent = 'Kekuatan: ' + label;
  }

  function setLoading(isLoading) {
    submitBtn.disabled = isLoading;
    submitSpinner.classList.toggle('hidden', !isLoading);
    submitLabel.textContent = isLoading ? 'Memverifikasi...' : 'Masuk';
  }

  var savedEmail = readSavedEmail();
  if (savedEmail) {
    emailInput.value = savedEmail;
    rememberMe.checked = true;
  }

  emailInput.addEventListener('blur', function () {
    touched.email = true;
    setFieldError(emailInput, emailError, validateEmail());
  });

  emailInput.addEventListener('input', function () {
    setBanner('', '');
    if (touched.email) {
      setFieldError(emailInput, emailError, validateEmail());
    }
  });

  passwordInput.addEventListener('blur', function () {
    touched.password = true;
    setFieldError(passwordInput, passwordError, validatePassword());
  });

  passwordInput.addEventListener('input', function () {
    setBanner('', '');
    updatePasswordStrength();
    if (touched.password) {
      setFieldError(passwordInput, passwordError, validatePassword());
    }
  });

  togglePassword.addEventListener('click', function () {
    var isHidden = passwordInput.type === 'password';
    passwordInput.type = isHidden ? 'text' : 'password';
    togglePassword.setAttribute('aria-pressed', String(isHidden));
    togglePassword.setAttribute(
      'aria-label',
      isHidden ? 'Sembunyikan kata sandi' : 'Tampilkan kata sandi'
    );
    eyeOpen.classList.toggle('hidden', isHidden);
    eyeClosed.classList.toggle('hidden', !isHidden);
    passwordInput.focus();
  });

  forgotBtn.addEventListener('click', function () {
    var typedEmail = emailInput.value.trim();
    if (typedEmail && isValidEmail(typedEmail)) {
      setBanner('info', 'Tautan reset kata sandi dapat dikirimkan ke ' + typedEmail + ' setelah backend autentikasi dihubungkan.');
    } else {
      setBanner('info', 'Masukkan alamat email yang valid terlebih dahulu untuk meminta reset kata sandi.');
      emailInput.focus();
    }
  });

  registerNoteBtn.addEventListener('click', function () {
    setBanner('info', 'Pendaftaran akun baru dikelola oleh administrator ruang kerja Anda.');
  });

  form.addEventListener('submit', function (event) {
    event.preventDefault();
    touched.email = true;
    touched.password = true;

    var emailMsg = validateEmail();
    var passwordMsg = validatePassword();

    setFieldError(emailInput, emailError, emailMsg);
    setFieldError(passwordInput, passwordError, passwordMsg);

    if (emailMsg || passwordMsg) {
      setBanner('error', 'Periksa kembali email dan kata sandi Anda.');
      if (emailMsg) {
        emailInput.focus();
      } else {
        passwordInput.focus();
      }
      return;
    }

    var cleanEmail = emailInput.value.trim();
    setBanner('', '');
    setLoading(true);

    window.setTimeout(function () {
      setLoading(false);
      saveEmail(rememberMe.checked ? cleanEmail : '');
      signedEmail.textContent = cleanEmail;
      rememberStatus.textContent = rememberMe.checked ? 'Email diingat di perangkat ini' : 'Sementara';
      loginView.classList.add('hidden');
      successView.classList.remove('hidden');
    }, 850);
  });

  logoutBtn.addEventListener('click', function () {
    successView.classList.add('hidden');
    loginView.classList.remove('hidden');
    passwordInput.value = '';
    touched.password = false;
    setFieldError(passwordInput, passwordError, '');
    updatePasswordStrength();
    setBanner('', '');
    passwordInput.focus();
  });
})();
